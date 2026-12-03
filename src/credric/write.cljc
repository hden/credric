(ns credric.write
  (:require
   [credric.domain :as domain]))

(defn property-id? [value]
  (and (string? value) (boolean (re-matches #"[0-7][0-9A-HJKMNP-TV-Z]{25}" value))))

(defn caller [valid-id? context input]
  (let [actor (domain/parse-ref valid-id? (:actor context))
        client (domain/parse-ref valid-id? (:client context))
        token (:idempotency-key input)]
    (when (and actor (or (nil? (:client context)) client) (valid-id? token))
      {:actor actor :client client :idempotency-key token})))

(defn parse-write
  "Build a command from a trusted caller context and request data."
  [valid-id? context input]
  (let [caller (caller valid-id? context input)
        tuple (domain/parse-relationship valid-id? (:relationship input))
        expected (:expected-property-id input)]
    (if (and caller tuple
             (not (contains? input :expected-generation))
             (contains? #{:put :delete} (:operation input))
             (or (nil? expected) (property-id? expected)))
      (merge caller {:operation (:operation input) :relationship tuple}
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
      {:result (write-result {:changed? false :property-id current-property-id})}

      :else
      {:accept (if desired-present? :attributes :tombstone)})))
