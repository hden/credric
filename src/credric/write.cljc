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

(defn- remember [state key intent result]
  [(assoc-in state [:receipts key] {:intent intent :result result}) result])

(defn- append-version
  [state relationship {:keys [kind generation]} transaction]
  (let [transaction-id (:id transaction)
        version {:relationship relationship :generation generation
                 :kind kind :transaction-id transaction-id}]
    (-> state
        (assoc-in [:relationships relationship]
                  {:generation generation
                   :current-state-id (when (= :attributes kind) transaction-id)})
        (update-in [:history relationship] (fnil conj []) version)
        (assoc-in [:transactions transaction-id] transaction))))

(defn apply-write
  "Return [next-state result]. A storage adapter commits both state and receipt."
  [state command {:keys [transaction-id recorded-at]} admits-relationship?]
  (let [{:keys [actor client idempotency-key operation relationship
                expected-generation]} command
        receipt-key [actor client idempotency-key]
        intent (select-keys command [:operation :relationship :expected-generation])
        receipt (get-in state [:receipts receipt-key])
        head (get-in state [:relationships relationship])
        generation (get head :generation 0)
        present? (some? (:current-state-id head))
        desired-present? (= :put operation)]
    (cond
      receipt
      [state
       (if (= intent (:intent receipt))
         (assoc (:result receipt) :replayed? true)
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
      (remember state receipt-key intent {:changed? false :generation generation})

      (= generation max-generation)
      [state (domain/anomaly :unsupported :generation-exhausted
                             "The relationship has reached its maximum generation.")]

      :else
      (let [next-generation (inc generation)
            change {:kind (if desired-present? :attributes :tombstone)
                    :generation next-generation}
            transaction {:id transaction-id :recorded-at recorded-at
                         :actor actor :client client}
            next-state (append-version state relationship change transaction)]
        (remember next-state receipt-key intent
                  {:changed? true :generation next-generation
                   :transaction-id transaction-id})))))
