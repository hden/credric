(ns credric.migrations-test
  (:require [clojure.test :refer [deftest is testing]]
            [credric.migrations :as migrations])
  (:import [java.sql Connection DriverManager PreparedStatement SQLException]))

(defn- bind! [^PreparedStatement statement parameters]
  (doseq [[index parameter] (map-indexed vector parameters)]
    (.setObject statement (inc index) parameter))
  statement)

(defn- execute! [^Connection connection [sql & parameters]]
  (with-open [statement (bind! (.prepareStatement connection sql) parameters)]
    (.execute statement)))

(defn- query! [^Connection connection [sql & parameters]]
  (with-open [statement (bind! (.prepareStatement connection sql) parameters)
              result (.executeQuery statement)]
    (let [columns (.getMetaData result)]
      (loop [rows []]
        (if (.next result)
          (recur (conj rows (into {}
                                 (for [index (range 1 (inc (.getColumnCount columns)))]
                                   [(keyword (.getColumnLabel columns index))
                                    (.getObject result index)]))))
          rows)))))

(defn- sqlite-capabilities [connection]
  {:with-write-transaction
   (fn [f]
     (execute! connection ["BEGIN IMMEDIATE"])
     (try
       (let [result (f {:execute! (partial execute! connection)
                        :query! (partial query! connection)})]
         (execute! connection ["COMMIT"])
         result)
       (catch Exception failure
         (try
           (execute! connection ["ROLLBACK"])
           (catch Exception rollback-failure
             (.addSuppressed failure rollback-failure)))
         (throw failure))))})

(deftest per-tenant-migrations-are-repeatable
  (with-open [first-tenant (DriverManager/getConnection "jdbc:sqlite::memory:")
              second-tenant (DriverManager/getConnection "jdbc:sqlite::memory:")]
    (doseq [connection [first-tenant second-tenant]]
      (execute! connection ["PRAGMA foreign_keys = ON"])
      (let [database (sqlite-capabilities connection)]
        (is (= ["001-initial"] (migrations/migrate! database)))
        (is (= [] (migrations/migrate! database)))
        (is (= [{:id "001-initial"}]
               (query! connection ["SELECT id FROM schema_migration"])))
        (is (= [{:name "relationship"}]
               (query! connection ["SELECT name FROM sqlite_master WHERE name = 'relationship'"])))
        (is (empty? (query! connection ["PRAGMA foreign_key_check"])))))))

(deftest divergent-ledger-stops-migrations
  (with-open [connection (DriverManager/getConnection "jdbc:sqlite::memory:")]
    (let [database (sqlite-capabilities connection)
          initial (migrations/bundled-migrations)]
      (migrations/migrate! database initial)
      (testing "editing an applied migration is refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Migration history differs"
                              (migrations/migrate! database
                                                   (update-in initial [0 :sql] str "\n-- changed\n")))))
      (testing "an older binary refuses a newer ledger"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Migration history differs"
                              (migrations/migrate! database [])))))))

(deftest invalid-statement-rolls-back-schema-and-ledger
  (with-open [connection (DriverManager/getConnection "jdbc:sqlite::memory:")]
    (let [database (sqlite-capabilities connection)
          initial (migrations/bundled-migrations)]
      (migrations/migrate! database initial)
      (is (thrown? SQLException
                   (migrations/migrate! database
                                        (conj initial {:id "002-broken"
                                                       :sql (str "CREATE TABLE probe (id INTEGER);\n"
                                                                 "--;;\n"
                                                                 "INSERT INTO missing VALUES(1);")}))))
      (is (empty? (query! connection ["SELECT name FROM sqlite_master WHERE name = 'probe'"])))
      (is (= [{:id "001-initial"}]
             (query! connection ["SELECT id FROM schema_migration"])))
      (is (= ["002-broken"]
             (migrations/migrate! database
                                  (conj initial {:id "002-broken" :sql "CREATE TABLE probe (id INTEGER);"})))))))
