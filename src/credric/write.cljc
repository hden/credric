(ns credric.write
  (:require
   [credric.domain :as domain]))

;; API generation tokens must round-trip through JavaScript without losing precision.
(def ^:private max-generation 9007199254740991)

(defn parse-write
  "Build a command from a trusted caller context and request data."
  [valid-id? context input]
  (let [actor (domain/parse-ref valid-id? (:actor context))
        raw-client (:client context)
        client (domain/parse-ref valid-id? raw-client)
        tuple (domain/parse-relationship valid-id? (:relationship input))
        idempotency-key (:idempotency-key input)
        expected-generation (:expected-generation input)]
    (if (and actor (or (nil? raw-client) client) tuple
             (valid-id? idempotency-key)
             (contains? #{:put :delete} (:operation input))
             (or (nil? expected-generation)
                 (and (integer? expected-generation)
                      (<= 0 expected-generation max-generation))))
      {:actor actor :client client :idempotency-key idempotency-key
       :operation (:operation input) :relationship tuple
       :expected-generation expected-generation}
      (domain/anomaly :incorrect :invalid-write
        "A relationship, operation, caller and idempotency key are required."))))

(defn- write-result [{:keys [id changed? generation]}]
  (cond-> {:changed? changed? :generation generation}
    changed? (assoc :transaction-id id)))

(defn- accept [state key transaction]
  [(-> state
       (assoc-in [:write-transaction-ids key] (:id transaction))
       (assoc-in [:write-transactions (:id transaction)] transaction))
   (write-result transaction)])

(defn- append-version
  [state relationship {:keys [id kind generation]} transaction]
  (let [version {:id id :relationship relationship :generation generation
                 :kind kind :transaction-id (:id transaction)}]
    (-> state
        (assoc-in [:relationships relationship]
                  {:generation generation
                   :current-property-id (when (= :attributes kind) id)})
        (update-in [:history relationship] (fnil conj []) version))))

(defn apply-write
  "Return [next-state result]. A storage adapter commits both state and the accepted transaction."
  [state command {:keys [transaction-id record-id recorded-at]} admits-relationship?]
  (let [{:keys [actor client idempotency-key operation relationship
                expected-generation]} command
        request-key [actor client idempotency-key]
        intent (select-keys command [:operation :relationship :expected-generation])
        prior-id (get-in state [:write-transaction-ids request-key])
        prior (get-in state [:write-transactions prior-id])
        transaction {:id transaction-id :recorded-at recorded-at
                     :actor actor :client client :idempotency-key idempotency-key
                     :intent intent}
        head (get-in state [:relationships relationship])
        generation (get head :generation 0)
        present? (some? (:current-property-id head))
        desired-present? (= :put operation)]
    (cond
      prior
      [state
       (if (= intent (:intent prior))
         (assoc (write-result prior) :replayed? true)
         (domain/anomaly :conflict :idempotency-key-reused
                         "The key is already bound to a different write."))]

      (and desired-present?
           (not (admits-relationship? (:model state) relationship)))
      [state (domain/anomaly :incorrect :relationship-not-in-model
                             "The active model does not allow this relationship.")]

      (and (some? expected-generation) (not= generation expected-generation))
      [state (domain/anomaly :conflict :generation-mismatch
                             "The relationship has changed.")]

      (= desired-present? present?)
      (accept state request-key (assoc transaction :changed? false :generation generation))

      (= generation max-generation)
      [state (domain/anomaly :unsupported :generation-exhausted
                             "The relationship has reached its maximum generation.")]

      :else
      (let [next-generation (inc generation)
            change {:id record-id :kind (if desired-present? :attributes :tombstone)
                    :generation next-generation}
            next-state (append-version state relationship change transaction)]
        (accept next-state request-key
                (assoc transaction :changed? true :generation next-generation))))))
