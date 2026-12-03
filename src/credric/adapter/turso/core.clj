(ns credric.adapter.turso.core
  (:import
   (java.sql Connection DriverManager PreparedStatement ResultSetMetaData SQLException)))

(defn- bind! [^PreparedStatement statement parameters]
  (doseq [[index parameter] (map-indexed vector parameters)]
    (.setObject statement (inc index) parameter)))

(defn execute! [^Connection connection {:keys [statement]}]
  (let [[sql & parameters] statement]
    (with-open [prepared (.prepareStatement connection sql)]
      (bind! prepared parameters)
      (.execute prepared))))

(defn query [^Connection connection {:keys [statement]}]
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

(defn with-connection
  "Open an exclusively owned tenant connection for the duration of run."
  [{:keys [database-file run]}]
  (with-open [connection (DriverManager/getConnection (str "jdbc:turso:" database-file))]
    (execute! connection {:statement ["PRAGMA foreign_keys = ON"]})
    (run connection)))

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
