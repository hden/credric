(ns credric.core
  (:require [credric.domain :as domain]
            [credric.policy :as policy]
            [credric.relationship :as relationship]
            [credric.souther :as souther]))

(defn check
  "Evaluate permissions using a single tenant snapshot."
  [{:keys [read-state]} input]
  (let [query (domain/parse-check input)]
    (if (:cognitect.anomalies/category query)
      query
      (let [state (read-state)]
        {:allowed (policy/allowed? (:model state)
                                   (relationship/active-tuples state) query)}))))

(defn write!
  "Commit a relationship change as a trusted caller.
  The host application authenticates and authorizes the caller."
  [{:keys [transact! now new-id]} context input]
  (let [command (domain/parse-write context input)]
    (if (:cognitect.anomalies/category command)
      command
      (let [transaction {:transaction-id (new-id) :recorded-at (now)}]
        (transact! #(relationship/apply-write % command transaction souther/decide-relationship))))))

(defn history
  "Read immutable relationship history with the recorded actor for each change."
  [{:keys [read-state]} input]
  (if-let [tuple (domain/parse-relationship input)]
    (let [state (read-state)]
      (mapv #(assoc % :transaction (get-in state [:transactions (:transaction-id %)]))
            (get-in state [:history tuple])))
    (domain/anomaly :incorrect :invalid-relationship "Invalid relationship reference.")))
