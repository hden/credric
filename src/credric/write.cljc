(ns credric.write
  (:require
   [credric.domain :as domain]))

(defn property-id? [value]
  (and (string? value) (boolean (re-matches #"[0-7][0-9A-HJKMNP-TV-Z]{25}" value))))

(defn parse-write
  "Build a command from a trusted caller context and request data."
  [valid-id? context input]
  (let [actor (domain/parse-ref valid-id? (:actor context))
        raw-client (:client context)
        client (domain/parse-ref valid-id? raw-client)
        tuple (domain/parse-relationship valid-id? (:relationship input))
        idempotency-key (:idempotency-key input)
        expected (:expected-property-id input)]
    (if (and actor (or (nil? raw-client) client) tuple
             (valid-id? idempotency-key)
             (not (contains? input :expected-generation))
             (contains? #{:put :delete} (:operation input))
             (or (nil? expected) (property-id? expected)))
      (merge {:actor actor :client client :idempotency-key idempotency-key
              :operation (:operation input) :relationship tuple}
             (select-keys input [:expected-property-id]))
      (domain/anomaly :incorrect :invalid-write
        "A relationship, operation, caller and idempotency key are required. An expected property ID must be a ULID or null."))))

(defn write-result [{:keys [id changed? property-id]}]
  (cond-> {:changed? changed? :property-id property-id}
    changed? (assoc :transaction-id id)))

(defn intent [command]
  (select-keys command [:operation :relationship :expected-property-id]))

(defn decide
  "Decide a command using the persisted request result and relationship head."
  [command {:keys [prior model current-property-id]} admits-relationship?]
  (let [{:keys [operation relationship expected-property-id]} command
        present? (some? current-property-id)
        desired-present? (= :put operation)]
    (cond
      prior
      {:result (if (= (intent command) (:intent prior))
                 (assoc (write-result prior) :replayed? true)
                 (domain/anomaly :conflict :idempotency-key-reused
                                 "The key is already bound to a different write."))}

      (and (contains? command :expected-property-id)
           (not= current-property-id expected-property-id))
      {:result (domain/anomaly :conflict :property-mismatch
                               "The current property is different from the expected property.")}

      (and desired-present?
           (not (admits-relationship? model relationship)))
      {:result (domain/anomaly :incorrect :relationship-not-in-model
                               "The active model does not allow this relationship.")}

      (= desired-present? present?)
      {:accept {:changed? false}}

      :else
      {:accept {:changed? true :kind (if desired-present? :attributes :tombstone)}})))
