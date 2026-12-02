(ns credric.core
  (:require
   [credric.domain :as domain]
   [credric.policy :as policy]
   [credric.souther :as souther]
   [credric.write :as write]))

(defn- active-tuples [state]
  (keep (fn [[tuple head]] (when (:current-property-id head) tuple))
        (:relationships state)))

(defn check
  "Evaluate permissions using a single tenant snapshot."
  [{:keys [read-state]} input]
  (let [query (domain/parse-check souther/valid-identifier? input)]
    (if (:cognitect.anomalies/category query)
      query
      (let [state (read-state)]
        {:allowed (policy/allowed? (:model state)
                                   (active-tuples state) query)}))))

(defn write!
  "Commit a relationship change as a trusted caller.
  The host application authenticates and authorizes the caller."
  [{:keys [transact! now new-id]} context input]
  (let [command (write/parse-write souther/valid-identifier? context input)]
    (if (:cognitect.anomalies/category command)
      command
      (let [transaction {:transaction-id (new-id) :record-id (new-id) :recorded-at (now)}]
        (transact! #(write/apply-write % command transaction souther/admits-relationship?))))))

(defn history
  "Read immutable relationship history with the recorded actor for each change."
  [{:keys [read-state]} input]
  (if-let [tuple (domain/parse-relationship souther/valid-identifier? input)]
    (let [state (read-state)]
      (mapv (fn [version]
              (let [transaction (get-in state [:write-transactions (:transaction-id version)])]
                (assoc version :transaction (select-keys transaction [:id :recorded-at :actor :client]))))
            (get-in state [:history tuple])))
    (domain/anomaly :incorrect :invalid-relationship "Invalid relationship reference.")))
