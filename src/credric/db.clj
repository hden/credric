(ns credric.db
  (:import
   (java.sql Connection DriverManager PreparedStatement ResultSetMetaData)))

(defn- bind! [^PreparedStatement statement parameters]
  (doseq [[index parameter] (map-indexed vector parameters)]
    (.setObject statement (inc index) parameter))
  statement)

(defn execute! [^Connection connection [sql & parameters]]
  (with-open [statement (bind! (.prepareStatement connection sql) parameters)]
    (.execute statement)))

(defn query! [^Connection connection [sql & parameters]]
  (with-open [statement (bind! (.prepareStatement connection sql) parameters)
              result (.executeQuery statement)]
    (let [^ResultSetMetaData columns (.getMetaData result)]
      (loop [rows []]
        (if (.next result)
          (recur (conj rows (into {}
                              (for [index (range 1 (inc (.getColumnCount columns)))]
                                [(keyword (.getColumnLabel columns index))
                                 (.getObject result index)]))))
          rows)))))

(defn connect [database-file]
  (let [connection (DriverManager/getConnection (str "jdbc:turso:" database-file))]
    (try
      (execute! connection ["PRAGMA foreign_keys = ON"])
      connection
      (catch Exception failure
        (.close connection)
        (throw failure)))))

(defn- in-transaction [connection begin f]
  (locking connection
    (execute! connection [begin])
    (try
      (let [result (f {:execute! (partial execute! connection)
                       :query! (partial query! connection)})]
        (execute! connection ["COMMIT"])
        result)
      (catch Throwable failure
        (try
          (execute! connection ["ROLLBACK"])
          (catch Exception rollback-failure
            (.addSuppressed failure rollback-failure)))
        (throw failure)))))

(defn capabilities [connection]
  {:with-write-transaction (partial in-transaction connection "BEGIN IMMEDIATE")})
