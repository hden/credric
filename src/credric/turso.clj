(ns credric.turso
  (:require
   [clojure.data.json :as json]
   [credric.domain :as domain]
   [credric.id :as id]
   [credric.metadata :as metadata]
   [credric.migrations :as migrations]
   [credric.policy :as policy]
   [credric.write :as write]
   [honey.sql :as sql])
  (:import
   (java.io Closeable)
   (java.sql Connection DriverManager PreparedStatement ResultSetMetaData)
   (java.time Instant)
   (java.time.format DateTimeFormatterBuilder)))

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
    {:relations (for [[[object relation] subjects] (sort-by (comp vec key) relations)]
                  [(qualified-text object) (qualified-text relation)
                   (mapv #(mapv qualified-text %) (sort-by vec subjects))])
     :permissions (for [[[object permission] rules] (sort-by (comp vec key) permissions)]
                    [(qualified-text object) (qualified-text permission)
                     (update-vals rules #(mapv qualified-text (sort %)))])}))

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

(defn- encode-reference [{:keys [type authority id]}]
  (if type (json/write-str [(qualified-text type) authority id]) ""))

(defn- decode-reference [value]
  (when (seq value)
    (let [[type authority id] (json/read-str value)]
      {:type (keyword type) :authority authority :id id})))

(defn- active-models [query! where]
  (query! (sql (cond-> {:select [[:d.id :model_id] [:p.id :property_id] :p.definition_json]
                        :from [[:authorization_model :d]]
                        :join [[:authorization_model_property :p]
                               [:and [:= :p.id :d.current_property_id] [:= :p.authorization_model_id :d.id]]]}
                 where (assoc :where where)))))

(def ^:private timestamp-format (.toFormatter (.appendInstant (DateTimeFormatterBuilder.) 9)))

(defn- now [] (.format timestamp-format (Instant/now)))

(defn- initialize-model! [execute! model]
  (let [created-at (now)
        transaction-id (id/new-id)
        model-id (id/new-id)
        property-id (id/new-id)
        audit {:created_at created-at :created_by_transaction_id transaction-id}]
    (insert! execute! :transaction
             {:id transaction-id :created_at created-at
              :actor_ref (encode-reference {:type :credric.system/service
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

(defn- prepare-model! [{:keys [execute! query!]} model]
  (when (some? model)
    (when-let [error (policy/model-error model)]
      (throw (ex-info "Invalid initial authorization model" error))))
  (let [models (active-models query! nil)]
    (case (count models)
      0 (if model
          (initialize-model! execute! model)
          (throw (ex-info "An initial model is required for a new database" {})))
      1 (let [{:keys [model_id definition_json]} (first models)
              persisted (decode-model definition_json)]
          (when (and model (not= persisted (decode-model (encode-model model))))
            (throw (ex-info "The initial model differs from the active model" {})))
          model_id)
      (throw (ex-info "Multiple active models in the database" {})))))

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

(defn- read-relationships [query! model-id filters]
  (let [tuple (tuple-fields model-id filters)
        columns (cond-> [:authorization_model_id]
                  (:target filters) (into [:target_kind_key :target_ref])
                  (:subject filters) (into [:subject_kind_key :subject_ref])
                  (:relation filters) (conj :relation_key)
                  (contains? filters :subject-relation) (conj :subject_relation_key))]
    (mapv row-tuple
          (query! (sql {:select [:target_kind_key :target_ref :relation_key
                                 :subject_kind_key :subject_ref :subject_relation_key]
                        :from [:relationship]
                        :where (conj (row-matches (select-keys tuple columns))
                                     [:<> :current_property_id nil])})))))

(defn- read-snapshot [query! model-id]
  (let [{:keys [id definition]} (read-model query! model-id)]
    {:model definition :property-id id
     :relationships (read-relationships query! model-id {})}))

(defn- encode-intent [{:keys [operation relationship expected-property-id] :as intent}]
  (json/write-str [(name operation) (tuple-fields nil relationship)
                   (when (contains? intent :expected-property-id)
                     ["if-current" expected-property-id])]))

(defn- decode-intent [encoded]
  (let [value (json/read-str encoded :key-fn keyword)]
    (when (vector? value)
      (let [[operation fields expected] value]
        (cond-> {:operation (keyword operation) :relationship (row-tuple fields)}
          expected (assoc :expected-property-id (second expected)))))))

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

(defn- request-key [command]
  {:actor_ref (encode-reference (:actor command))
   :client_ref (encode-reference (:client command))
   :idempotency_key (:idempotency-key command)})

(defn- record-transaction! [execute! key-fields encoded-intent]
  (let [transaction (assoc key-fields :id (id/new-id) :created_at (now) :intent_json encoded-intent)]
    (insert! execute! :transaction transaction)
    transaction))

(defn- accept-command! [execute! command key-fields head fields model-property-id kind]
  (let [transaction (record-transaction! execute! key-fields (encode-intent (write/intent command)))
        record-id (id/new-id)]
    (append-relationship! execute! head fields transaction record-id kind model-property-id)
    (write/write-result {:id (:id transaction) :changed? true
                         :property-id (when (= :attributes kind) record-id)})))

(defn- commit-command! [{:keys [execute! query!]} model-id command decide]
  (let [key-fields (request-key command)
        fields (tuple-fields model-id (:relationship command))
        head (find-one query! :relationship (row-matches fields))]
    (if-let [prior (find-one query! :transaction (row-matches key-fields))]
      (let [intent (decode-intent (:intent_json prior))
            property (when (and head (= :put (:operation intent)) (= (write/intent command) intent))
                       (find-one query! :relationship_property
                                 [:and [:= :relationship_id (:id head)]
                                  [:= :created_by_transaction_id (:id prior)]]))]
        (:result (decide {:prior {:id (:id prior) :property-id (:id property)
                                  :changed? true :intent intent}})))
      (let [model (when (= :put (:operation command)) (read-model query! model-id))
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
                                     :actor (decode-reference actor_ref) :client (decode-reference client_ref)}}
                guarded_by_property_id (assoc :guarded-by-property-id guarded_by_property_id)))
            (sort-by (juxt :created_at :id) (concat properties tombstones))))
    []))

(defn- metadata-storage [kind]
  (case kind
    (:tenant :resource :principal) {:atom :reference :property :reference_property}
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

(defn- reference-key [{:keys [kind ref]}]
  {:target_kind (name kind) :target_ref (encode-reference ref)})

(defn- metadata-address
  [query! model-id {:keys [kind relationship] :as target}]
  (let [{:keys [atom property]} (metadata-storage kind)
        atom-key (case kind
                   (:tenant :resource :principal) (reference-key target)
                   :relationship (tuple-fields model-id relationship)
                   {:id model-id})
        head (when atom-key (find-one query! atom (row-matches atom-key)))
        property-id (:current_property_id head)
        state (when property-id (find-one query! property [:= :id property-id]))]
    (when (case kind
            (:resource :principal) (some? head)
            :tenant true
            (:role :permission) (and state (declaration-exists? (decode-model (:definition_json state)) target))
            (some? state))
      {:atom atom :property property
       :atom-key (if (and head (:id head)) (select-keys head [:id]) atom-key)
       :owner-fields (case kind
                       (:tenant :resource :principal) atom-key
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
  (if (string? owner) owner (encode-reference owner)))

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
                 (:tenant :resource :principal) (:owner-fields location)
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
            rows (sort-by (juxt :created_at :id) (concat properties tombstones))]
        (:history
          (reduce (fn [{:keys [last-state history] :as result} row]
                    (let [state (visible-metadata row prefix)]
                      (if (= last-state state)
                        result
                        {:last-state state
                         :history (conj history {:id (:id row) :metadata state
                                                 :transaction {:id (:transaction_id row)
                                                               :recorded-at (:created_at row)
                                                               :actor (decode-reference (:actor_ref row))
                                                               :client (decode-reference (:client_ref row))}})})))
                  {:last-state {:label {} :attribute {}} :history []} rows)))
      [])))

(defn- metadata-intent
  [{:keys [target scope owner property-kind set remove expected-property-id] :as command}]
  (let [{:keys [kind ref relationship object-kind-key key]} target]
    {"operation" "patch-metadata"
     "target" [(name kind) (when ref (encode-reference ref))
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

(defn- change-result [transaction]
  {:transaction-id (:id transaction) :changed? true})

(defn- replay-change [prior intent]
  (if (= intent (json/read-str (:intent_json prior)))
    (assoc (change-result prior) :replayed? true)
    (domain/anomaly :conflict :idempotency-key-reused "The key is already bound to a different write.")))

(defn- register-reference! [{:keys [query! execute!]} {:keys [target] :as command}]
  (let [key-fields (request-key command)
        {:keys [kind ref]} target
        address (reference-key target)
        intent {"operation" "register-reference" "target" [(name kind) (encode-reference ref)]}]
    (if-let [prior (find-one query! :transaction (row-matches key-fields))]
      (replay-change prior intent)
      (if (find-one query! :reference (row-matches address))
        {:changed? false}
        (let [transaction (record-transaction! execute! key-fields (json/write-str intent))]
          (store-metadata! execute! {:atom :reference :property :reference_property
                                     :atom-key address :owner-fields address}
                           {} transaction)
          (change-result transaction))))))

(defn- commit-metadata!
  [{:keys [query! execute!]} model-id {:keys [target scope owner expected-property-id] :as command}]
  (let [key-fields (request-key command)
        intent (metadata-intent command)]
    (if-let [prior (find-one query! :transaction (row-matches key-fields))]
      (replay-change prior intent)
      (if-let [{:keys [state slot] :as location} (metadata-address query! model-id target)]
        (if (and (contains? command :expected-property-id) (not= expected-property-id (:id state)))
          (domain/anomaly :conflict :property-mismatch "The current property is different from the expected property.")
          (let [before (snapshot-values state)
                after (apply-metadata-patch before (scope-prefix slot scope owner) command)]
            (if (= before after)
              {:changed? false}
              (let [transaction (record-transaction! execute! key-fields (json/write-str intent))]
                (store-metadata! execute! location after transaction)
                (change-result transaction)))))
        (domain/anomaly :not-found :metadata-target-not-found "The metadata target is absent.")))))

(defn- publish-model!
  [{:keys [query! execute!]} model-id {:keys [model expected-property-id] :as command} compatibility-error]
  (let [key-fields (request-key command)
        encoded-model (encode-model model)
        canonical-model (decode-model encoded-model)
        intent {"operation" "publish-model" "model" (json/read-str encoded-model)
                "expected" expected-property-id}
        current (read-model query! model-id)]
    (if-let [prior (find-one query! :transaction (row-matches key-fields))]
      (let [result (replay-change prior intent)]
        (if (:replayed? result)
          (assoc result :property-id
            (:id (find-one query! :authorization_model_property
                           [:and [:= :authorization_model_id model-id]
                            [:= :created_by_transaction_id (:id prior)]])))
          result))
      (cond
        (not= expected-property-id (:id current))
        (domain/anomaly :conflict :property-mismatch "The current property is different from the expected property.")

        (= canonical-model (:definition current))
        {:changed? false :property-id (:id current)}

        :else
        (if-let [error (compatibility-error (read-relationships query! model-id {}))]
          error
          (let [prior-property (find-one query! :authorization_model_property [:= :id (:id current)])
                retained-properties
                (into {}
                      (filter (fn [[[slot] _]]
                                (or (empty? slot)
                                    (let [[kind object-key key] (json/read-str slot)]
                                      (declaration-exists? canonical-model
                                                           {:kind (keyword kind) :object-kind-key (keyword object-key)
                                                            :key (keyword key)})))))
                      (snapshot-values prior-property))
                transaction (record-transaction! execute! key-fields (json/write-str intent))
                property-id (id/new-id)]
            (insert! execute! :authorization_model_property
                     {:id property-id :authorization_model_id model-id :definition_json encoded-model
                      :metadata_json (encode-snapshot retained-properties)
                      :created_at (:created_at transaction) :created_by_transaction_id (:id transaction)})
            (execute! (sql {:update :authorization_model :set {:current_property_id property-id}
                            :where [:= :id model-id]}))
            {:changed? true :transaction-id (:id transaction) :property-id property-id}))))))

(defn- snapshot-targets [kind row]
  (case kind
    (:resource :principal) [[{:kind kind :ref (decode-reference (:target_ref row))} ""]]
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
                            (#{:tenant :resource :principal} kind) (assoc :where [:= :h.target_kind (name kind)])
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
                                     commit-metadata! read-metadata find-metadata read-metadata-history register-reference!
                                     current-model publish-model! read-relationships]
  Closeable
  (close [_]
    (locking connection
      (.close ^Connection connection))))

(defn open!
  "Open the database selected by the host. Supply :model on first open."
  ([database-file] (open! database-file {}))
  ([database-file {:keys [model] :as options}]
   (when (seq (dissoc options :model))
     (throw (ex-info "Open options support only :model. Select the tenant database in the host."
                     {:options (keys options)})))
   (let [connection (connect database-file)
         {:keys [with-write-transaction] :as database} (capabilities connection)
         read-transaction (partial in-transaction connection "BEGIN")]
     (try
       (migrations/migrate! database)
       (let [model-id (with-write-transaction #(prepare-model! % model))]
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
             (read-transaction (fn [{:keys [query!]}] (scoped-history query! model-id target scope owner))))
           (fn [command]
             (with-write-transaction #(register-reference! % command)))
           #(read-transaction (fn [{:keys [query!]}] (read-model query! model-id)))
           (fn [command compatibility-error]
             (with-write-transaction #(publish-model! % model-id command compatibility-error)))
           (fn [filters]
             (read-transaction (fn [{:keys [query!]}] (read-relationships query! model-id filters))))))
       (catch Throwable failure
         (try
           (.close ^Connection connection)
           (catch Exception close-failure
             (.addSuppressed failure close-failure)))
         (throw failure))))))
