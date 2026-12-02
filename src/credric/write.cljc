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

(defn write-result [{:keys [id changed? generation]}]
  (cond-> {:changed? changed? :generation generation}
    changed? (assoc :transaction-id id)))

(defn intent [command]
  (select-keys command [:operation :relationship :expected-generation]))

(defn decide
  "Decide a command using the persisted request result and relationship head."
  [command {:keys [prior model head]} admits-relationship?]
  (let [{:keys [operation relationship expected-generation]} command
        generation (get head :generation 0)
        present? (some? (:current-property-id head))
        desired-present? (= :put operation)]
    (cond
      prior
      {:result (if (= (intent command) (:intent prior))
                 (assoc (write-result prior) :replayed? true)
                 (domain/anomaly :conflict :idempotency-key-reused
                                 "The key is already bound to a different write."))}

      (and desired-present?
           (not (admits-relationship? model relationship)))
      {:result (domain/anomaly :incorrect :relationship-not-in-model
                               "The active model does not allow this relationship.")}

      (and (some? expected-generation) (not= generation expected-generation))
      {:result (domain/anomaly :conflict :generation-mismatch
                               "The relationship has changed.")}

      (= desired-present? present?)
      {:accept {:changed? false :generation generation}}

      (= generation max-generation)
      {:result (domain/anomaly :unsupported :generation-exhausted
                               "The relationship has reached its maximum generation.")}

      :else
      {:accept {:changed? true :generation (inc generation)
                :kind (if desired-present? :attributes :tombstone)}})))
