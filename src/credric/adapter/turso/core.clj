(ns credric.adapter.turso.core
  (:import
   (java.sql Connection DriverManager PreparedStatement ResultSetMetaData SQLException)))

(deftype ^:private TenantConnection [^Connection jdbc inspect-query])

(defn- bind! [^PreparedStatement statement parameters]
  (doseq [[index parameter] (map-indexed vector parameters)]
    (.setObject statement (inc index) parameter)))

(defn execute! [^TenantConnection connection {:keys [statement]}]
  (let [[sql & parameters] statement]
    (with-open [prepared (.prepareStatement (.-jdbc connection) sql)]
      (bind! prepared parameters)
      (.execute prepared))))

(defn- query-rows [^Connection connection statement]
  (let [[sql & parameters] statement]
    (with-open [prepared (.prepareStatement connection sql)]
      (bind! prepared parameters)
      (with-open [result (.executeQuery prepared)]
        (let [^ResultSetMetaData columns (.getMetaData result)]
          (loop [rows []]
            (if (.next result)
              (recur (conj rows (into {}
                                  (for [index (range 1 (inc (.getColumnCount columns)))]
                                    [(keyword (.getColumnLabel columns index))
                                     (.getObject result index)]))))
              rows)))))))

(defn query [^TenantConnection connection {:keys [statement worktable]}]
  (let [jdbc (.-jdbc connection)]
    (when-let [inspect-query (.-inspect-query connection)]
      (let [[sql & parameters] statement]
        (inspect-query {:sql sql
                        :worktable worktable
                        :plan (query-rows jdbc (into [(str "EXPLAIN QUERY PLAN " sql)] parameters))})))
    (query-rows jdbc statement)))

(defn with-connection
  "Open an exclusively owned tenant connection for the duration of run."
  [{:keys [database-file inspect-query run]}]
  (with-open [jdbc (DriverManager/getConnection (str "jdbc:turso:" database-file))]
    (let [connection (->TenantConnection jdbc inspect-query)]
      (execute! connection {:statement ["PRAGMA foreign_keys = ON"]})
      (run connection))))

(defn with-write-transaction!
  "Run one synchronous write transaction on the caller's scoped connection."
  [connection {:keys [run]}]
  (execute! connection {:statement ["BEGIN IMMEDIATE"]})
  (try
    (let [result (run connection)]
      (execute! connection {:statement ["COMMIT"]})
      result)
    (catch Exception failure
      (try
        (execute! connection {:statement ["ROLLBACK"]})
        (catch SQLException rollback-failure
          (.addSuppressed failure rollback-failure)))
      (throw failure))))
