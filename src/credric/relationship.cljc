(ns credric.relationship
  (:require [credric.domain :as domain]
            [credric.policy :as policy]))

(defn active-tuples [state]
  (keep (fn [[tuple head]] (when (:current-state-id head) tuple))
        (:relationships state)))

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
  [state command {:keys [transaction-id recorded-at]} decide]
  (let [{:keys [actor client idempotency-key operation relationship
                expected-generation]} command
        receipt-key [actor client idempotency-key]
        intent (select-keys command [:operation :relationship :expected-generation])
        receipt (get-in state [:receipts receipt-key])
        head (get-in state [:relationships relationship])
        generation (get head :generation 0)
        present? (some? (:current-state-id head))]
    (cond
      receipt
      [state
       (if (= intent (:intent receipt))
         (assoc (:result receipt) :replayed? true)
         (domain/anomaly :conflict :idempotency-key-reused
                         "The key is already bound to a different write."))]

      (and (= :put operation)
           (not (policy/compatible-relationship? (:model state) relationship)))
      [state (domain/anomaly :incorrect :relationship-not-in-model
                             "The active model does not allow this relationship.")]

      :else
      (let [{:keys [kind] :as decision} (decide generation present? operation expected-generation)]
        (case kind
          :generation-mismatch
          [state (domain/anomaly :conflict :generation-mismatch
                                 "The relationship has changed.")]

          :generation-exhausted
          [state (domain/anomaly :unsupported :generation-exhausted
                                 "The relationship has reached its maximum generation.")]

          :no-change
          (remember state receipt-key intent {:changed? false :generation generation})

          (:attributes :tombstone)
          (let [transaction {:id transaction-id :recorded-at recorded-at
                             :actor actor :client client}
                next-state (append-version state relationship decision transaction)]
            (remember next-state receipt-key intent
                      {:changed? true :generation (:generation decision)
                       :transaction-id transaction-id})))))))
