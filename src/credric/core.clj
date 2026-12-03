(ns credric.core
  (:require
   [credric.domain :as domain]
   [credric.metadata :as metadata]
   [credric.policy :as policy]
   [credric.souther :as souther]
   [credric.write :as write]))

(defn check
  "Evaluate permissions using a single tenant snapshot."
  [{:keys [snapshot]} input]
  (let [query (domain/parse-check souther/valid-identifier? input)]
    (if (:cognitect.anomalies/category query)
      query
      (let [{:keys [model relationships]} (snapshot)]
        {:allowed (policy/allowed? model relationships query)}))))

(defn write!
  "Commit a relationship change as a trusted caller.
  The host application authenticates and authorizes the caller."
  [{:keys [commit-command!]} context input]
  (let [command (write/parse-write souther/valid-identifier? context input)]
    (if (:cognitect.anomalies/category command)
      command
      (commit-command! command #(write/decide command % souther/admits-relationship?)))))

(defn history
  "Read immutable relationship history with the recorded actor for each change."
  [{:keys [read-history]} input]
  (if-let [tuple (domain/parse-relationship souther/valid-identifier? input)]
    (read-history tuple)
    (domain/anomaly :incorrect :invalid-relationship "Invalid relationship reference.")))

(defn register-reference!
  "Register a resource or principal reference for metadata. The host authorizes this operation."
  [{:keys [register-reference!]} context input]
  (let [command (metadata/parse-registration souther/valid-identifier? context input)]
    (if (:cognitect.anomalies/category command)
      command
      (register-reference! command))))

(defn patch-metadata!
  "Apply a target metadata patch. The host authorizes access to the target."
  [{:keys [commit-metadata!]} context input]
  (let [command (metadata/parse-patch souther/valid-identifier? context input)]
    (if (:cognitect.anomalies/category command)
      command
      (commit-metadata! command))))

(defn- query-metadata [query context {:keys [target scope]}]
  (let [target (metadata/parse-target souther/valid-identifier? target)
        owner (metadata/scope-owner souther/valid-identifier? context scope)]
    (if (and target owner)
      (query target scope owner)
      (domain/anomaly :incorrect :invalid-metadata-query "A target and controlled scope are required."))))

(defn get-metadata
  "Read metadata in a caller-controlled scope on a target authorized by the host."
  [{:keys [read-metadata]} context input]
  (query-metadata read-metadata context input))

(defn metadata-history
  "Return metadata changes and their transactions in a caller-controlled scope."
  [{:keys [read-metadata-history]} context input]
  (query-metadata read-metadata-history context input))

(defn list-metadata
  "Find targets matching a scoped property. The host authorizes use of this listing."
  [{:keys [find-metadata]} context {:keys [kind scope property-kind key] :as input}]
  (let [owner (metadata/scope-owner souther/valid-identifier? context scope)
        key-id (domain/qualified-id key)]
    (if (and owner key-id
             (#{:tenant :authorization-model :relationship :role :permission :resource :principal} kind)
             (#{:label :attribute} property-kind))
      (find-metadata (assoc (select-keys input [:kind :scope :property-kind :value])
                       :owner owner :key key-id))
      (domain/anomaly :incorrect :invalid-metadata-query "A target kind, controlled scope, property kind and key are required."))))

(defn current-model
  "Read the active authorization model and its property ID."
  [{:keys [current-model]}]
  (let [{:keys [id definition]} (current-model)]
    {:property-id id :model definition}))

(defn preview-model
  "Evaluate supplied checks against the current and candidate models on one snapshot."
  [{:keys [snapshot]} {:keys [model checks] :or {checks []}}]
  (if-let [error (policy/model-error model)]
    error
    (let [parsed (when (sequential? checks)
                   (mapv #(domain/parse-check souther/valid-identifier? %) checks))]
      (if (and parsed (not-any? :cognitect.anomalies/category parsed))
        (let [{active :model :keys [property-id relationships]} (snapshot)]
          (or (policy/compatibility-error model relationships souther/admits-relationship?)
              (let [before (policy/evaluator active relationships)
                    after (policy/evaluator model relationships)]
                {:property-id property-id
                 :checks (mapv (fn [query] {:check query :before (before query) :after (after query)}) parsed)})))
        (domain/anomaly :incorrect :invalid-check "Model preview requires valid check inputs.")))))

(defn publish-model!
  "Publish a model if its declarations admit the current relationships. The host authorizes the caller."
  [{:keys [publish-model!]} context {:keys [model expected-property-id] :as input}]
  (if-let [caller (write/caller souther/valid-identifier? context input)]
    (if (write/property-id? expected-property-id)
      (or (policy/model-error model)
          (publish-model! (assoc caller :model model :expected-property-id expected-property-id)
                          #(policy/compatibility-error model % souther/admits-relationship?)))
      (domain/anomaly :incorrect :invalid-model-write "Publishing requires the expected model property ULID."))
    (domain/anomaly :incorrect :invalid-model-write "Publishing requires a caller and an idempotency key.")))

(defn read-relationships
  "Read active stored relationships matching optional target, subject and relation filters."
  [{:keys [read-relationships]} filters]
  (let [parsers {:target #(domain/parse-ref souther/valid-identifier? %)
                 :subject #(domain/parse-ref souther/valid-identifier? %)
                 :relation domain/qualified-id
                 :subject-relation domain/qualified-id}
        parsed (when (and (map? filters) (every? parsers (keys filters)))
                 (reduce-kv (fn [result key value]
                              (if (and (= :subject-relation key) (nil? value))
                                (assoc result key nil)
                                (if-let [parsed-value ((parsers key) value)]
                                  (assoc result key parsed-value)
                                  (reduced nil))))
                            {} filters))]
    (if parsed
      (read-relationships parsed)
      (domain/anomaly :incorrect :invalid-relationship-filter "Supply valid relationship filters."))))

(defn filter-resources
  "Filter the host application's candidate resource references by permission."
  [{:keys [snapshot]} {:keys [principal permission candidates]}]
  (let [principal (domain/parse-ref souther/valid-identifier? principal)
        permission (domain/qualified-id permission)
        candidates (when (sequential? candidates)
                     (mapv #(domain/parse-ref souther/valid-identifier? %) candidates))]
    (if (and principal permission candidates (every? some? candidates))
      (let [{:keys [model relationships]} (snapshot)
            allowed? (policy/evaluator model relationships)]
        (filterv #(allowed? {:principal principal :permission permission :resource %}) candidates))
      (domain/anomaly :incorrect :invalid-resource-filter "Filtering requires a principal, permission and candidate resources."))))
