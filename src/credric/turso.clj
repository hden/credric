(ns credric.turso
  (:require
   [clojure.data.json :as json]
   [credric.domain :as domain]
   [credric.id :as id]
   [credric.metadata :as metadata]
   [credric.migrations :as migrations]
   [credric.souther :as souther]
   [credric.write :as write]
   [honey.sql :as sql])
  (:import
   (java.io Closeable)
   (java.sql Connection DriverManager PreparedStatement ResultSetMetaData)
   (java.time Instant LocalDate ZoneOffset)
   (java.time.format DateTimeFormatterBuilder DateTimeParseException)))

(defn- bind! [^PreparedStatement statement parameters]
  (doseq [[index parameter] (map-indexed vector parameters)]
    (.setObject statement (inc index) parameter))
  statement)

(defn execute! [^Connection connection [sql & parameters]]
  (with-open [statement (bind! (.prepareStatement connection sql) parameters)]
    (.execute statement)))

(defn query! [^Connection connection [sql & parameters]]
  (with-open [statement (bind! (.prepareStatement connection sql) parameters)
              result (.executeQuery statement)]
    (let [^ResultSetMetaData columns (.getMetaData result)]
      (loop [rows []]
        (if (.next result)
          (recur (conj rows (into {}
                              (for [index (range 1 (inc (.getColumnCount columns)))]
                                [(keyword (.getColumnLabel columns index))
                                 (.getObject result index)]))))
          rows)))))

(defn connect [database-file]
  (let [connection (DriverManager/getConnection (str "jdbc:turso:" database-file))]
    (try
      (execute! connection ["PRAGMA foreign_keys = ON"])
      connection
      (catch Exception failure
        (.close connection)
        (throw failure)))))

(defn- in-transaction [connection begin f]
  (locking connection
    (execute! connection [begin])
    (try
      (let [result (f {:execute! (partial execute! connection)
                       :query! (partial query! connection)})]
        (execute! connection ["COMMIT"])
        result)
      (catch Throwable failure
        (try
          (execute! connection ["ROLLBACK"])
          (catch Exception rollback-failure
            (.addSuppressed failure rollback-failure)))
        (throw failure)))))

(defn capabilities [connection]
  {:with-write-transaction (partial in-transaction connection "BEGIN IMMEDIATE")})

(defn- sql [query]
  (sql/format query {:quoted true}))

(defn- insert! [execute! table row]
  (execute! (sql {:insert-into table :values [row]})))

(defn- find-one [query! table where]
  (first (query! (sql {:select [:*] :from [table] :where where}))))

(defn- qualified-text [id]
  (when id (subs (str id) 1)))

(defn- encode-model [{:keys [relations permissions]}]
  (json/write-str
    {:relations (for [[[object relation] subjects] relations]
                  [(qualified-text object) (qualified-text relation)
                   (mapv #(mapv qualified-text %) subjects)])
     :permissions (for [[[object permission] rules] permissions]
                    [(qualified-text object) (qualified-text permission)
                     (update-vals rules #(mapv qualified-text %))])}))

(defn- decode-model [text]
  (let [{:keys [relations permissions]} (json/read-str text :key-fn keyword)]
    (when-not (and (vector? relations) (vector? permissions))
      (throw (ex-info "Stored policy is not in the supported format" {})))
    {:relations (into {}
                      (map (fn [[object relation subjects]]
                             [[(keyword object) (keyword relation)]
                              (into #{} (map #(mapv keyword %)) subjects)]))
                      relations)
     :permissions (into {}
                        (map (fn [[object permission rules]]
                               [[(keyword object) (keyword permission)]
                                (update-vals rules #(into #{} (map keyword) %))]))
                        permissions)}))

(defn- encode-caller [{:keys [type authority id]}]
  (if type (json/write-str [(qualified-text type) authority id]) ""))

(defn- read-json [value options]
  (try
    (json/read-str value options)
    (catch Exception _ nil)))

(defn- decode-caller [value]
  (when (seq value)
    (let [decoded (read-json value {})]
      (if (and (vector? decoded) (= 3 (count decoded)) (every? string? decoded))
        (let [[type authority id] decoded]
          {:type (keyword type) :authority authority :id id})
        value))))

(defn- active-models [query! where]
  (query! (sql (cond-> {:select [[:d.id :model_id] [:p.id :property_id] :p.definition_json]
                        :from [[:authorization_model :d]]
                        :join [[:authorization_model_property :p]
                               [:and [:= :p.id :d.current_property_id] [:= :p.authorization_model_id :d.id]]]}
                 where (assoc :where where)))))

(def ^:private timestamp-format (.toFormatter (.appendInstant (DateTimeFormatterBuilder.) 9)))

(defn- now [] (.format timestamp-format (Instant/now)))

(defn- history-time [value]
  (try
    (.format timestamp-format (Instant/parse value))
    (catch DateTimeParseException _
      (try
        (.format timestamp-format (.toInstant (.atStartOfDay (LocalDate/parse value) ZoneOffset/UTC)))
        (catch DateTimeParseException _ value)))))

(defn- initialize-model! [execute! model]
  (let [created-at (now)
        transaction-id (id/new-id)
        model-id (id/new-id)
        property-id (id/new-id)
        audit {:created_at created-at :created_by_transaction_id transaction-id}]
    (insert! execute! :transaction
             {:id transaction-id :created_at created-at :changed 1
              :actor_ref (encode-caller {:type :credric.system/service
                                         :authority "credric" :id "bootstrap"})
              :client_ref ""})
    (insert! execute! :authorization_model {:id model-id :created_at created-at})
    (insert! execute! :authorization_model_property
             (assoc audit :id property-id :authorization_model_id model-id
                    :definition_json (encode-model model)))
    (execute! (sql {:update :authorization_model
                    :set {:current_property_id property-id}
                    :where [:= :id model-id]}))
    model-id))

(defn- prepare-tenant! [{:keys [execute! query!]} tenant-id model]
  (if-let [registered (find-one query! :tenant [:= :singleton 1])]
    (when-not (= tenant-id (:id registered))
      (throw (ex-info "The database belongs to a different tenant" {:tenant-id tenant-id})))
    (insert! execute! :tenant {:id tenant-id}))
  (let [models (active-models query! nil)]
    (case (count models)
      0 (if model
          (initialize-model! execute! model)
          (throw (ex-info "An initial model is required for a new tenant" {:tenant-id tenant-id})))
      1 (let [{:keys [model_id definition_json]} (first models)
              persisted (decode-model definition_json)]
          (when (and model (not= persisted (decode-model (encode-model model))))
            (throw (ex-info "The initial model differs from the active model" {:tenant-id tenant-id})))
          model_id)
      (throw (ex-info "Multiple active models in the tenant database" {:tenant-id tenant-id})))))

(defn- read-model [query! model-id]
  (if-let [row (first (active-models query! [:= :d.id model-id]))]
    {:id (:property_id row) :definition (decode-model (:definition_json row))}
    (throw (ex-info "Active policy is missing from the database" {:model-id model-id}))))

(defn- tuple-fields [model-id {:keys [target relation subject subject-relation]}]
  {:authorization_model_id model-id
   :target_kind_key (qualified-text (:type target))
   :target_ref (json/write-str [(:authority target) (:id target)])
   :relation_key (qualified-text relation)
   :subject_kind_key (qualified-text (:type subject))
   :subject_ref (json/write-str [(:authority subject) (:id subject)])
   :subject_relation_key (or (qualified-text subject-relation) "")})

(defn- row-tuple [row]
  (let [[target-authority target-id] (json/read-str (:target_ref row))
        [subject-authority subject-id] (json/read-str (:subject_ref row))]
    {:target {:type (keyword (:target_kind_key row)) :authority target-authority :id target-id}
     :subject {:type (keyword (:subject_kind_key row)) :authority subject-authority :id subject-id}
     :relation (keyword (:relation_key row))
     :subject-relation (some-> (:subject_relation_key row) not-empty keyword)}))

(defn- row-matches [fields]
  (into [:and] (map (fn [[column value]] [:= column value])) fields))

(defn- read-snapshot [query! model-id]
  {:model (:definition (read-model query! model-id))
   :relationships (mapv row-tuple
                        (query! (sql {:select [:target_kind_key :target_ref :relation_key
                                               :subject_kind_key :subject_ref :subject_relation_key]
                                      :from [:relationship]
                                      :where [:and [:= :authorization_model_id model-id]
                                              [:<> :current_property_id nil]]})))})

(defn- encode-intent [{:keys [operation relationship expected-property-id] :as intent}]
  (json/write-str [(name operation) (tuple-fields nil relationship)
                   (when (contains? intent :expected-property-id)
                     ["if-current" expected-property-id])]))

(defn- decode-intent [encoded]
  (let [decoded (read-json encoded {:key-fn keyword})]
    (when (and (vector? decoded) (= 3 (count decoded)))
      (let [[operation relationship expected] decoded
            fields (if (:target_kind_key relationship)
                     relationship
                     (assoc relationship
                            :target_kind_key (:target_type_id relationship)
                            :subject_kind_key (:subject_type_id relationship)
                            :relation_key (:relation_id relationship)
                            :subject_relation_key (:subject_relation_id relationship)))]
        (cond-> {:operation (keyword operation) :relationship (row-tuple fields)}
          (vector? expected) (assoc :expected-property-id (second expected))
          (integer? expected) (assoc :unresolved-legacy-precondition expected))))))

(defn- append-relationship! [execute! head fields transaction record-id kind model-property-id]
  (let [relationship-id (or (:id head) (id/new-id))
        property? (= :attributes kind)
        record {:id record-id :relationship_id relationship-id
                :created_at (:created_at transaction) :created_by_transaction_id (:id transaction)}]
    (when-not head
      (insert! execute! :relationship
               (assoc fields :id relationship-id :created_at (:created_at transaction))))
    (if property?
      (insert! execute! :relationship_property
               (assoc record :authorization_model_id (:authorization_model_id fields)
                      :guarded_by_property_id model-property-id))
      (insert! execute! :relationship_tombstone record))
    (execute! (sql {:update :relationship
                    :set {:current_property_id (when property? record-id)}
                    :where [:= :id relationship-id]}))))

(defn- accept-command! [execute! command request-key head fields model-property-id {:keys [changed? kind]}]
  (let [transaction (merge request-key
                           {:id (id/new-id) :created_at (now) :changed (if changed? 1 0)
                            :intent_json (encode-intent (write/intent command))})
        record-id (when changed? (id/new-id))
        property-id (if changed?
                      (when (= :attributes kind) record-id)
                      (:current_property_id head))]
    (insert! execute! :transaction transaction)
    (when changed?
      (append-relationship! execute! head fields transaction record-id kind model-property-id))
    (when property-id
      (execute! (sql {:update :transaction :set {:result_relationship_property_id property-id}
                      :where [:= :id (:id transaction)]})))
    (write/write-result {:id (:id transaction) :changed? changed? :property-id property-id})))

(defn- request-key [command]
  {:actor_ref (encode-caller (:actor command))
   :client_ref (encode-caller (:client command))
   :idempotency_key (:idempotency-key command)})

(defn- commit-command! [{:keys [execute! query!]} model-id command decide]
  (let [key-fields (request-key command)]
    (if-let [prior (find-one query! :transaction (row-matches key-fields))]
      (:result (decide {:prior {:id (:id prior) :property-id (:result_relationship_property_id prior)
                                :changed? (= 1 (:changed prior))
                                :intent (decode-intent (:intent_json prior))}}))
      (let [fields (tuple-fields model-id (:relationship command))
            head (find-one query! :relationship (row-matches fields))
            model (when (= :put (:operation command)) (read-model query! model-id))
            {:keys [result accept]} (decide {:current-property-id (:current_property_id head)
                                             :model (:definition model)})]
        (if accept
          (accept-command! execute! command key-fields head fields (:id model) accept)
          result)))))

(defn- history-rows [query! table relationship-id]
  (query! (sql {:select (into [:v.id :v.created_at [:t.id :transaction_id] :t.actor_ref :t.client_ref]
                          (when (= :relationship_property table) [:v.guarded_by_property_id]))
                :from [[table :v]]
                :join [[:transaction :t] [:= :t.id :v.created_by_transaction_id]]
                :where [:= :v.relationship_id relationship-id]})))

(defn- read-history [query! model-id tuple]
  (if-let [{:keys [id]} (find-one query! :relationship (row-matches (tuple-fields model-id tuple)))]
    (let [properties (map #(assoc % :kind :attributes) (history-rows query! :relationship_property id))
          tombstones (map #(assoc % :kind :tombstone) (history-rows query! :relationship_tombstone id))]
      (mapv (fn [{:keys [id kind transaction_id created_at actor_ref client_ref guarded_by_property_id]}]
              (cond-> {:id id :relationship tuple :kind kind :transaction-id transaction_id
                       :transaction {:id transaction_id :recorded-at created_at
                                     :actor (decode-caller actor_ref) :client (decode-caller client_ref)}}
                guarded_by_property_id (assoc :guarded-by-property-id guarded_by_property_id)))
            (sort-by (juxt (comp history-time :created_at) :id) (concat properties tombstones))))
    []))

(defn- metadata-storage [kind]
  (case kind
    (:resource :principal) {:atom :external_annotation :property :external_annotation_property}
    :tenant {:atom :tenant :property :tenant_property}
    :relationship {:atom :relationship :property :relationship_property}
    (:authorization-model :role :permission)
    {:atom :authorization_model :property :authorization_model_property}))

(defn- declaration-slot [{:keys [kind object-kind-key key]}]
  (if (metadata/declaration-kinds kind)
    (json/write-str [(name kind) (qualified-text object-kind-key) (qualified-text key)])
    ""))

(defn- declaration-exists? [definition {:keys [kind object-kind-key key]}]
  (case kind
    :role (contains? (:relations definition) [object-kind-key key])
    :permission (contains? (:permissions definition) [object-kind-key key])
    true))

(defn- metadata-address
  [query! model-id {:keys [kind ref relationship] :as target}]
  (let [{:keys [atom property]} (metadata-storage kind)
        atom-key (case kind
                   (:resource :principal) {:target_kind (name kind) :target_ref (encode-caller ref)}
                   :tenant (some-> (find-one query! :tenant [:= :singleton 1]) (select-keys [:id]))
                   :relationship (tuple-fields model-id relationship)
                   {:id model-id})
        head (when atom-key (find-one query! atom (row-matches atom-key)))
        property-id (:current_property_id head)
        state (when property-id (find-one query! property [:= :id property-id]))]
    (when (case kind
            (:resource :principal) true
            :tenant (some? head)
            (:role :permission) (and state (declaration-exists? (decode-model (:definition_json state)) target))
            (some? state))
      {:atom atom :property property
       :atom-key (if (and head (:id head)) (select-keys head [:id]) atom-key)
       :owner-fields (case kind
                       (:resource :principal) atom-key
                       :tenant {:tenant_id (:id head)}
                       :relationship (select-keys state [:relationship_id :authorization_model_id :guarded_by_property_id])
                       (select-keys state [:authorization_model_id :definition_json]))
       :slot (declaration-slot target) :state state :head head})))

(defn- snapshot-values [state]
  (into {}
        (map (fn [[slot scope owner kind key value]] [[slot scope owner kind key] value]))
        (json/read-str (or (:metadata_json state) "[]"))))

(defn- encode-snapshot [values]
  (json/write-str (mapv (fn [[address value]] (conj address value))
                        (sort-by key values))))

(defn- metadata-owner [owner]
  (if (string? owner) owner (encode-caller owner)))

(defn- scope-prefix [slot scope owner]
  [slot (name scope) (metadata-owner owner)])

(defn- visible-metadata [state prefix]
  (reduce-kv (fn [result address value]
               (if (= prefix (subvec address 0 3))
                 (let [[_ _ _ kind key] address]
                   (assoc-in result [(keyword kind) (keyword key)] value))
                 result))
             {:label {} :attribute {}} (snapshot-values state)))

(defn- scoped-query [query! model-id target scope owner]
  (if-let [{:keys [state slot]} (metadata-address query! model-id target)]
    {:property-id (:id state)
     :metadata (visible-metadata state (scope-prefix slot scope owner))}
    (domain/anomaly :not-found :metadata-target-not-found "The metadata target is absent.")))

(defn- metadata-history-rows [query! table fields]
  (query! (sql {:select (cond-> [:p.id :p.created_at [:t.id :transaction_id] :t.actor_ref :t.client_ref]
                          (not= :relationship_tombstone table) (conj :p.metadata_json))
                :from [[table :p]]
                :join [[:transaction :t] [:= :p.created_by_transaction_id :t.id]]
                :where (row-matches fields)})))

(defn- scoped-history [query! model-id {:keys [kind relationship] :as target} scope owner]
  (let [location (metadata-address query! model-id target)
        fields (case kind
                 (:resource :principal) (:owner-fields location)
                 :tenant (select-keys (:owner-fields location) [:tenant_id])
                 :relationship (when-let [head (find-one query! :relationship
                                                 (row-matches (tuple-fields model-id relationship)))]
                                 {:relationship_id (:id head)})
                 (select-keys (:owner-fields location) [:authorization_model_id]))]
    (if (seq fields)
      (let [prefix (scope-prefix (declaration-slot target) scope owner)
            {:keys [property]} (metadata-storage kind)
            properties (metadata-history-rows query! property fields)
            tombstones (when (= :relationship kind)
                         (metadata-history-rows query! :relationship_tombstone fields))
            rows (sort-by (juxt (comp history-time :created_at) :id) (concat properties tombstones))]
        (:history
          (reduce (fn [{:keys [last-state history] :as result} row]
                    (let [state (visible-metadata row prefix)]
                      (if (= last-state state)
                        result
                        {:last-state state
                         :history (conj history {:id (:id row) :metadata state
                                                 :transaction {:id (:transaction_id row)
                                                               :recorded-at (:created_at row)
                                                               :actor (decode-caller (:actor_ref row))
                                                               :client (decode-caller (:client_ref row))}})})))
                  {:last-state {:label {} :attribute {}} :history []} rows)))
      [])))

(defn- metadata-intent
  [{:keys [target scope owner property-kind set remove expected-property-id] :as command}]
  (let [{:keys [kind ref relationship object-kind-key key]} target]
    {"operation" "patch-metadata"
     "target" [(name kind) (when ref (encode-caller ref))
               (when relationship
                 (->> (dissoc (tuple-fields nil relationship) :authorization_model_id)
                      (map (fn [[field value]] [(name field) value]))
                      (into {})))
               (qualified-text object-kind-key) (qualified-text key)]
     "scope" (name scope)
     "owner" (metadata-owner owner)
     "property_kind" (name property-kind)
     "set" (update-keys set qualified-text)
     "remove" (mapv qualified-text remove)
     "expected" (when (contains? command :expected-property-id)
                  ["if-current" expected-property-id])}))

(defn- apply-metadata-patch [values prefix {:keys [property-kind set remove]}]
  (let [address #(conj prefix (name property-kind) (qualified-text %))]
    (reduce-kv (fn [next-values key value] (assoc next-values (address key) value))
               (apply dissoc values (map address remove))
               set)))

(defn- store-metadata! [execute! {:keys [atom property atom-key owner-fields head]} values transaction]
  (let [property-id (id/new-id)]
    (when-not head
      (insert! execute! atom atom-key))
    (insert! execute! property
             (merge owner-fields
                    {:id property-id :metadata_json (encode-snapshot values)
                     :created_at (:created_at transaction) :created_by_transaction_id (:id transaction)}))
    (execute! (sql {:update atom :set {:current_property_id property-id}
                    :where (row-matches atom-key)}))))

(defn- metadata-result [transaction]
  {:transaction-id (:id transaction) :changed? (= 1 (:changed transaction))})

(defn- commit-metadata!
  [{:keys [query! execute!]} model-id {:keys [target scope owner expected-property-id] :as command}]
  (let [key-fields (request-key command)
        intent (metadata-intent command)]
    (if-let [prior (find-one query! :transaction (row-matches key-fields))]
      (if (= intent (read-json (:intent_json prior) {}))
        (assoc (metadata-result prior) :replayed? true)
        (domain/anomaly :conflict :idempotency-key-reused "The key is already bound to a different write."))
      (if-let [{:keys [state slot] :as location} (metadata-address query! model-id target)]
        (if (and (contains? command :expected-property-id) (not= expected-property-id (:id state)))
          (domain/anomaly :conflict :property-mismatch "The current property is different from the expected property.")
          (let [before (snapshot-values state)
                after (apply-metadata-patch before (scope-prefix slot scope owner) command)
                changed? (not= before after)
                transaction (merge key-fields {:id (id/new-id) :created_at (now)
                                               :intent_json (json/write-str intent)
                                               :changed (if changed? 1 0)})]
            (insert! execute! :transaction transaction)
            (when changed?
              (store-metadata! execute! location after transaction))
            (metadata-result transaction)))
        (domain/anomaly :not-found :metadata-target-not-found "The metadata target is absent.")))))

(defn- external-target [kind value]
  (let [reference (decode-caller value)]
    (if (map? reference)
      {:kind kind :ref reference}
      {:kind kind :legacy-ref value})))

(defn- snapshot-targets [kind row]
  (case kind
    (:resource :principal) [[(external-target kind (:target_ref row)) ""]]
    :relationship [[{:kind kind :relationship (row-tuple row)} ""]]
    (:role :permission)
    (mapv (fn [[object-key key]]
            (let [target {:kind kind :object-kind-key object-key :key key}]
              [target (declaration-slot target)]))
          (sort (keys (get (decode-model (:definition_json row))
                           (if (= :role kind) :relations :permissions)))))
    [[{:kind kind} ""]]))

(defn- find-metadata
  [query! model-id {:keys [kind scope owner property-kind key value] :as filter-spec}]
  (let [{:keys [atom property]} (metadata-storage kind)
        rows (query! (sql (cond-> {:select [:h.* :p.metadata_json]
                                   :from [[atom :h]]
                                   :join [[property :p] [:= :p.id :h.current_property_id]]
                                   :order-by [[:h.current_property_id :asc]]}
                            (#{:resource :principal} kind) (assoc :where [:= :h.target_kind (name kind)])
                            (= :relationship kind) (assoc :where [:= :h.authorization_model_id model-id])
                            (#{:authorization-model :role :permission} kind)
                            (assoc :select [:p.definition_json :p.metadata_json] :where [:= :h.id model-id]))))
        property-path [(name property-kind) (qualified-text key)]]
    (into []
          (mapcat (fn [row]
                    (let [values (snapshot-values row)]
                      (keep (fn [[target slot]]
                              (let [address (into (scope-prefix slot scope owner) property-path)]
                                (when (and (contains? values address)
                                           (or (not (contains? filter-spec :value))
                                               (= value (get values address))))
                                  target)))
                            (snapshot-targets kind row)))))
          rows)))

(defrecord ^:private TenantDatabase [connection snapshot commit-command! read-history
                                     commit-metadata! read-metadata find-metadata read-metadata-history]
  Closeable
  (close [_]
    (locking connection
      (.close ^Connection connection))))

(defn open!
  "Open an embedded tenant DB and apply bundled migrations.
  Supply :tenant-id and, on first open, :model. Use with-open to release the connection."
  [database-file {:keys [tenant-id model]}]
  (when-not (souther/valid-identifier? tenant-id)
    (throw (ex-info "A valid tenant ID is required" {})))
  (let [connection (connect database-file)
        {:keys [with-write-transaction] :as database} (capabilities connection)
        read-transaction (partial in-transaction connection "BEGIN")]
    (try
      (migrations/migrate! database)
      (let [model-id (with-write-transaction #(prepare-tenant! % tenant-id model))]
        (->TenantDatabase
          connection
          #(read-transaction (fn [{:keys [query!]}] (read-snapshot query! model-id)))
          (fn [command decide]
            (with-write-transaction #(commit-command! % model-id command decide)))
          (fn [tuple]
            (read-transaction (fn [{:keys [query!]}] (read-history query! model-id tuple))))
          (fn [command]
            (with-write-transaction #(commit-metadata! % model-id command)))
          (fn [target scope owner]
            (read-transaction (fn [{:keys [query!]}] (scoped-query query! model-id target scope owner))))
          (fn [filter-spec]
            (read-transaction (fn [{:keys [query!]}] (find-metadata query! model-id filter-spec))))
          (fn [target scope owner]
            (read-transaction (fn [{:keys [query!]}] (scoped-history query! model-id target scope owner))))))
      (catch Throwable failure
        (try
          (.close ^Connection connection)
          (catch Exception close-failure
            (.addSuppressed failure close-failure)))
        (throw failure)))))
