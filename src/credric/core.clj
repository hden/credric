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
