(ns credric.adapter.turso.core
  (:require
   [clojure.string :as str]
   [cognitect.anomalies :as-alias anomaly]
   [honey.sql :as sql]
   [ragtime.core :as ragtime]
   [ragtime.jdbc :as ragtime-jdbc])
  (:import
   (java.lang AutoCloseable)
   (java.sql Connection DriverManager PreparedStatement ResultSetMetaData SQLException)
   (tech.turso.exceptions TursoException)))

(defn- anomaly-category [operation ^SQLException failure]
  (let [code    (when (instance? TursoException failure)
                  (.name (.getResultCode ^TursoException failure)))
        message (or (.getMessage failure) "")]
    (case code
      ("SQLITE_BUSY" "SQLITE_LOCKED") ::anomaly/busy
      "SQLITE_INTERRUPT" ::anomaly/interrupted
      ("SQLITE_CONSTRAINT" "SQLITE_MISMATCH" "SQLITE_TOOBIG") ::anomaly/incorrect
      ("SQLITE_PERM" "SQLITE_AUTH" "SQLITE_READONLY") ::anomaly/forbidden
      ("SQLITE_CANTOPEN" "SQLITE_IOERR" "SQLITE_FULL") ::anomaly/unavailable
      (cond
        ;; Turso JDBC also reports step errors as uncoded SQLExceptions.
        (re-find #"^step\(\) returned invalid result: tursoStepResult\{stepResultName=BUSY," message) ::anomaly/busy
        (re-find #"^step\(\) returned invalid result: (?:CHECK|FOREIGN KEY|NOT NULL|PRIMARY KEY|UNIQUE) constraint failed"
                 message) ::anomaly/incorrect
        (= :connect operation) ::anomaly/unavailable
        :else ::anomaly/fault))))

(defn- sql-call [operation run]
  (try
    (run)
    (catch SQLException failure
      (let [category (anomaly-category operation failure)
            message  (case category
                       ::anomaly/busy "TursoDB is busy"
                       ::anomaly/interrupted "TursoDB operation was interrupted"
                       ::anomaly/incorrect "TursoDB rejected the statement"
                       ::anomaly/forbidden "TursoDB denied the operation"
                       ::anomaly/unavailable "TursoDB is unavailable"
                       "TursoDB operation failed")]
        (throw (ex-info message {::anomaly/category category
                                 ::anomaly/message message
                                 ::operation operation}
                        failure))))))

(deftype ^:private TenantConnection [^Connection jdbc inspect-query]
  AutoCloseable
  (close [_]
    (sql-call :close #(.close jdbc))))

(defn- bind! [^PreparedStatement statement parameters]
  (doseq [[index parameter] (map-indexed vector parameters)]
    (.setObject statement (inc index) parameter)))

(defn- format-statement [statement]
  (sql/format statement {:quoted true :quoted-snake true :checking :strict}))

(defn execute! [^TenantConnection connection {:keys [statement]}]
  (sql-call :execute
    (fn []
      (let [[sql & parameters] (format-statement statement)
            ^Connection jdbc   (.-jdbc connection)]
        (with-open [prepared (.prepareStatement jdbc sql)]
          (bind! prepared parameters)
          (.execute prepared))))))

(defn- query-rows [^Connection connection statement]
  (sql-call :query
    (fn []
      (let [[sql & parameters] statement]
        (with-open [prepared (.prepareStatement connection sql)]
          (bind! prepared parameters)
          (with-open [result (.executeQuery prepared)]
            (let [^ResultSetMetaData columns (.getMetaData result)]
              (loop [rows []]
                (if (.next result)
                  (recur (conj rows (into {}
                                      (for [index (range 1 (inc (.getColumnCount columns)))]
                                        [(keyword (str/replace (.getColumnLabel columns index) "_" "-"))
                                         (.getObject result (int index))]))))
                  rows)))))))))

(defn query [^TenantConnection connection {:keys [statement worktable]}]
  (let [jdbc      (.-jdbc connection)
        formatted (format-statement statement)]
    (when-let [inspect-query (.-inspect-query connection)]
      (let [[sql & parameters] formatted]
        (inspect-query {:sql sql
                        :worktable worktable
                        :plan (query-rows jdbc (into [(str "EXPLAIN QUERY PLAN " sql)] parameters))})))
    (query-rows jdbc formatted)))

(defn with-connection
  "Open an exclusively owned tenant connection for the duration of run."
  [{:keys [database-file inspect-query run]}]
  (with-open [^TenantConnection connection (->TenantConnection
                                             (sql-call :connect #(DriverManager/getConnection (str "jdbc:turso:" database-file)))
                                             inspect-query)]
    (execute! connection {:statement {:raw "PRAGMA foreign_keys = ON"}})
    (run connection)))

(defn with-write-transaction!
  "Run one synchronous write transaction on the caller's scoped connection."
  [connection {:keys [run]}]
  (execute! connection {:statement {:raw "BEGIN IMMEDIATE"}})
  (try
    (let [result (run connection)]
      (execute! connection {:statement {:raw "COMMIT"}})
      result)
    (catch Throwable failure
      (try
        (execute! connection {:statement {:raw "ROLLBACK"}})
        (catch Throwable rollback-failure
          (when-not (identical? failure rollback-failure)
            (.addSuppressed failure rollback-failure))))
      (throw failure))))

(defn migrate!
  "Apply Ragtime migrations and record their IDs on the same Turso transaction."
  [^TenantConnection connection {:keys [resource-directory]}]
  ;; The outer Turso transaction covers both the DDL and Ragtime's ledger.
  (let [migrations (mapv #(assoc % :transactions false)
                         (ragtime-jdbc/load-resources resource-directory))
        datastore  (ragtime-jdbc/sql-database {:connection (.-jdbc connection) :transaction? false})]
    (with-write-transaction! connection
      {:run (fn [_]
              (sql-call :migrate #(ragtime/migrate-all datastore {} migrations)))})))
