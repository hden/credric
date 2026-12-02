(ns credric.relationship
  (:require [credric.domain :as domain]
            [credric.policy :as policy]))

(defn active-tuples [state]
  (keep (fn [[tuple head]] (when (:current-state-id head) tuple))
        (:relationships state)))

(defn- remember [state key intent result]
  [(assoc-in state [:receipts key] {:intent intent :result result}) result])

(defn apply-write
  "Return [next-state result]. A storage adapter commits both state and receipt."
  [state command {:keys [transaction-id recorded-at]}]
  (let [{:keys [actor client idempotency-key operation relationship
                expected-generation]} command
        receipt-key [actor client idempotency-key]
        intent (select-keys command [:operation :relationship :expected-generation])
        receipt (get-in state [:receipts receipt-key])
        head (get-in state [:relationships relationship])
        generation (get head :generation 0)
        active? (some? (:current-state-id head))
        desired-active? (= :put operation)]
    (cond
      receipt
      [state
       (if (= intent (:intent receipt))
         (assoc (:result receipt) :replayed? true)
         (domain/anomaly :conflict :idempotency-key-reused
                         "The key is already bound to a different write."))]

      (and desired-active?
           (not (policy/compatible-relationship? (:model state) relationship)))
      [state (domain/anomaly :incorrect :relationship-not-in-model
                             "The active model does not allow this relationship.")]

      (and (some? expected-generation) (not= generation expected-generation))
      [state (domain/anomaly :conflict :generation-mismatch
                             "The relationship has changed.")]

      (= desired-active? active?)
      (remember state receipt-key intent {:changed? false :generation generation})

      :else
      (let [next-generation (inc generation)
            version {:relationship relationship :generation next-generation
                     :kind (if desired-active? :attributes :tombstone)
                     :transaction-id transaction-id}
            transaction {:id transaction-id :recorded-at recorded-at
                         :actor actor :client client}
            next-state (-> state
                           (assoc-in [:relationships relationship]
                                     {:generation next-generation
                                      :current-state-id (when desired-active? transaction-id)})
                           (update-in [:history relationship] (fnil conj []) version)
                           (assoc-in [:transactions transaction-id] transaction))]
        (remember next-state receipt-key intent
                  {:changed? true :generation next-generation
                   :transaction-id transaction-id})))))
