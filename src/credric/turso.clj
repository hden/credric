(ns credric.turso
  (:require
   [clojure.data.json :as json]
   [credric.id :as id]
   [credric.migrations :as migrations]
   [credric.souther :as souther]
   [credric.write :as write]
   [honey.sql :as sql])
  (:import
   (java.io Closeable)
   (java.sql Connection DriverManager PreparedStatement ResultSetMetaData)
   (java.time Instant)))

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

(defn- decode-caller [value]
  (when (seq value)
    (let [[type authority id] (json/read-str value)]
      {:type (keyword type) :authority authority :id id})))

(defn- active-models [query! where]
  (query! (sql (cond-> {:select [[:d.id :model_id] :p.definition_json]
                        :from [[:authorization_model :d]]
                        :join [[:authorization_model_property :p]
                               [:and [:= :p.id :d.current_property_id] [:= :p.authorization_model_id :d.id]]]}
                 where (assoc :where where)))))

(defn- now [] (str (Instant/now)))

(defn- initialize-model! [execute! model]
  (let [created-at (now)
        transaction-id (id/new-id)
        model-id (id/new-id)
        property-id (id/new-id)
        audit {:created_at created-at :created_by_transaction_id transaction-id}]
    (insert! execute! :transaction
             {:id transaction-id :created_at created-at :changed 1 :generation 1
              :actor_ref (encode-caller {:type :credric.system/service
                                         :authority "credric" :id "bootstrap"})
              :client_ref ""})
    (insert! execute! :authorization_model {:id model-id :created_at created-at})
    (insert! execute! :authorization_model_property
             (assoc audit :id property-id :authorization_model_id model-id
                    :revision 1 :definition_json (encode-model model)))
    (insert! execute! :authorization_model_activation
             (assoc audit :id (id/new-id) :authorization_model_id model-id
                    :authorization_model_property_id property-id :generation 1))
    (execute! (sql {:update :authorization_model
                    :set {:generation 1 :current_property_id property-id}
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
    (decode-model (:definition_json row))
    (throw (ex-info "Active policy is missing from the database" {:model-id model-id}))))

(defn- tuple-fields [model-id {:keys [target relation subject subject-relation]}]
  {:authorization_model_id model-id
   :target_type_id (qualified-text (:type target))
   :target_ref (json/write-str [(:authority target) (:id target)])
   :relation_id (qualified-text relation)
   :subject_type_id (qualified-text (:type subject))
   :subject_ref (json/write-str [(:authority subject) (:id subject)])
   :subject_relation_id (or (qualified-text subject-relation) "")})

(defn- row-tuple [row]
  (let [[target-authority target-id] (json/read-str (:target_ref row))
        [subject-authority subject-id] (json/read-str (:subject_ref row))]
    {:target {:type (keyword (:target_type_id row)) :authority target-authority :id target-id}
     :subject {:type (keyword (:subject_type_id row)) :authority subject-authority :id subject-id}
     :relation (keyword (:relation_id row))
     :subject-relation (some-> (:subject_relation_id row) not-empty keyword)}))

(defn- row-matches [fields]
  (into [:and] (map (fn [[column value]] [:= column value])) fields))

(defn- read-snapshot [query! model-id]
  {:model (read-model query! model-id)
   :relationships (mapv row-tuple
                        (query! (sql {:select [:target_type_id :target_ref :relation_id
                                               :subject_type_id :subject_ref :subject_relation_id]
                                      :from [:relationship]
                                      :where [:and [:= :authorization_model_id model-id]
                                              [:<> :current_property_id nil]]})))})

(defn- encode-intent [{:keys [operation relationship expected-generation]}]
  (json/write-str [(name operation) (tuple-fields nil relationship) expected-generation]))

(defn- decode-intent [encoded]
  (let [[operation relationship expected-generation] (json/read-str encoded :key-fn keyword)]
    {:operation (keyword operation) :relationship (row-tuple relationship)
     :expected-generation expected-generation}))

(defn- append-relationship! [execute! head fields transaction kind]
  (let [relationship-id (or (:id head) (id/new-id))
        record-id (id/new-id)
        property? (= :attributes kind)]
    (when-not head
      (insert! execute! :relationship
               (assoc fields :id relationship-id :created_at (:created_at transaction))))
    (insert! execute! (if property? :relationship_property :relationship_tombstone)
             {:id record-id :relationship_id relationship-id :revision (:generation transaction)
              :created_at (:created_at transaction) :created_by_transaction_id (:id transaction)})
    (execute! (sql {:update :relationship
                    :set {:generation (:generation transaction)
                          :current_property_id (when property? record-id)}
                    :where [:= :id relationship-id]}))))

(defn- accept-command! [execute! command request-key head fields {:keys [changed? generation kind]}]
  (let [transaction (merge request-key
                           {:id (id/new-id) :created_at (now) :changed (if changed? 1 0)
                            :generation generation :intent_json (encode-intent (write/intent command))})]
    (insert! execute! :transaction transaction)
    (when changed?
      (append-relationship! execute! head fields transaction kind))
    (write/write-result (assoc transaction :changed? changed?))))

(defn- commit-command! [{:keys [execute! query!]} model-id command decide]
  (let [request-key {:actor_ref (encode-caller (:actor command))
                     :client_ref (encode-caller (:client command))
                     :idempotency_key (:idempotency-key command)}]
    (if-let [prior (find-one query! :transaction (row-matches request-key))]
      (:result (decide {:prior {:id (:id prior) :generation (:generation prior)
                                :changed? (= 1 (:changed prior))
                                :intent (decode-intent (:intent_json prior))}}))
      (let [fields (tuple-fields model-id (:relationship command))
            head (find-one query! :relationship (row-matches fields))
            {:keys [result accept]} (decide {:head (when head
                                                     {:generation (:generation head)
                                                      :current-property-id (:current_property_id head)})
                                             :model (when (= :put (:operation command))
                                                      (read-model query! model-id))})]
        (if accept
          (accept-command! execute! command request-key head fields accept)
          result)))))

(defn- revisions [query! table relationship-id]
  (query! (sql {:select [:v.id :v.revision [:t.id :transaction_id] :t.created_at
                         :t.actor_ref :t.client_ref]
                :from [[table :v]]
                :join [[:transaction :t] [:= :t.id :v.created_by_transaction_id]]
                :where [:= :v.relationship_id relationship-id]})))

(defn- read-history [query! model-id tuple]
  (if-let [{:keys [id]} (find-one query! :relationship (row-matches (tuple-fields model-id tuple)))]
    (let [properties (map #(assoc % :kind :attributes) (revisions query! :relationship_property id))
          tombstones (map #(assoc % :kind :tombstone) (revisions query! :relationship_tombstone id))]
      (mapv (fn [{:keys [id revision kind transaction_id created_at actor_ref client_ref]}]
              {:id id :relationship tuple :generation revision :kind kind :transaction-id transaction_id
               :transaction {:id transaction_id :recorded-at created_at
                             :actor (decode-caller actor_ref) :client (decode-caller client_ref)}})
            (sort-by :revision (concat properties tombstones))))
    []))

(defrecord ^:private TenantDatabase [connection snapshot commit-command! read-history]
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
            (read-transaction (fn [{:keys [query!]}] (read-history query! model-id tuple))))))
      (catch Throwable failure
        (try
          (.close ^Connection connection)
          (catch Exception close-failure
            (.addSuppressed failure close-failure)))
        (throw failure)))))
