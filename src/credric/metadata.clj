(ns credric.metadata
  (:require
   [credric.domain :as domain]
   [credric.write :as write]))

(def declaration-kinds #{:role :permission})

(defn parse-target [valid-id? {:keys [kind ref relationship object-kind-key key]}]
  (case kind
    (:resource :principal) (when-let [reference (domain/parse-ref valid-id? ref)]
                             {:kind kind :ref reference})
    :relationship (when-let [tuple (domain/parse-relationship valid-id? relationship)]
                    {:kind kind :relationship tuple})
    (:role :permission) (let [object-key (domain/qualified-id object-kind-key)
                              declaration-key (domain/qualified-id key)]
                          (when (and object-key declaration-key)
                            {:kind kind :object-kind-key object-key :key declaration-key}))
    (:tenant :authorization-model) {:kind kind}
    nil))

(defn scope-owner [valid-id? {:keys [actor client system?]} scope]
  (case scope
    :system (when (true? system?) "system")
    :user (domain/parse-ref valid-id? actor)
    :app (domain/parse-ref valid-id? client)
    nil))

(defn- json-data? [value]
  (cond
    (or (nil? value) (boolean? value) (string? value) (integer? value)) true
    (or (double? value) (float? value)) (Double/isFinite (double value))
    (map? value) (every? (fn [[k v]] (and (string? k) (json-data? v))) value)
    (vector? value) (every? json-data? value)
    :else false))

(defn parse-registration [valid-id? context input]
  (let [actor (domain/parse-ref valid-id? (:actor context))
        client (domain/parse-ref valid-id? (:client context))
        target (parse-target valid-id? (:target input))
        token (:idempotency-key input)]
    (if (and (#{:resource :principal} (:kind target))
             actor (or (nil? (:client context)) client) (valid-id? token))
      {:actor actor :client client :target target :idempotency-key token}
      (domain/anomaly :incorrect :invalid-reference-registration
        "Registration requires a resource or principal reference, a caller and an idempotency key."))))

(defn parse-patch [valid-id? context input]
  (let [{:keys [scope property-kind idempotency-key expected-property-id]} input
        target (parse-target valid-id? (:target input))
        owner (scope-owner valid-id? context scope)
        actor (domain/parse-ref valid-id? (:actor context))
        client (domain/parse-ref valid-id? (:client context))
        assignments (get input :set {})
        removals (get input :remove [])
        set-keys (when (map? assignments) (mapv domain/qualified-id (keys assignments)))
        remove-keys (when (sequential? removals) (mapv domain/qualified-id removals))]
    (if (and target owner actor (or (nil? (:client context)) client)
             (valid-id? idempotency-key)
             (#{:label :attribute} property-kind)
             (some? set-keys) (some? remove-keys)
             (every? some? set-keys) (every? some? remove-keys)
             (= (count (distinct set-keys)) (count set-keys))
             (not-any? (set set-keys) remove-keys)
             (every? (if (= :label property-kind) string? json-data?) (vals assignments))
             (or (nil? expected-property-id) (write/property-id? expected-property-id)))
      (merge {:target target :scope scope :owner owner :actor actor :client client
              :property-kind property-kind :idempotency-key idempotency-key
              :set (zipmap set-keys (vals assignments)) :remove (vec (sort (distinct remove-keys)))}
             (select-keys input [:expected-property-id]))
      (domain/anomaly :incorrect :invalid-metadata-patch
        "A metadata patch requires a target, controlled scope, property kind, valid keys and an idempotency key."))))
