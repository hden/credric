(ns credric.core
  (:require
   [credric.domain :as domain]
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
