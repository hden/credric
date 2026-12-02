(ns credric.migrations-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [credric.migrations :as migrations]
   [credric.sqlite :as sqlite])
  (:import
   (java.sql DriverManager SQLException)))

(deftest per-tenant-migrations-are-repeatable
  (with-open [first-tenant (DriverManager/getConnection "jdbc:sqlite::memory:")
              second-tenant (DriverManager/getConnection "jdbc:sqlite::memory:")]
    (doseq [connection [first-tenant second-tenant]]
      (sqlite/execute! connection ["PRAGMA foreign_keys = ON"])
      (let [database (sqlite/capabilities connection)]
        (is (= ["001-initial"] (migrations/migrate! database)))
        (is (= [] (migrations/migrate! database)))
        (is (= [{:id "001-initial"}]
               (sqlite/query! connection ["SELECT id FROM schema_migration"])))
        (is (= [{:name "relationship"}]
               (sqlite/query! connection ["SELECT name FROM sqlite_master WHERE name = 'relationship'"])))
        (is (empty? (sqlite/query! connection ["PRAGMA foreign_key_check"])))))))

(deftest divergent-ledger-stops-migrations
  (with-open [connection (DriverManager/getConnection "jdbc:sqlite::memory:")]
    (let [database (sqlite/capabilities connection)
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
    (let [database (sqlite/capabilities connection)
          initial (migrations/bundled-migrations)]
      (migrations/migrate! database initial)
      (is (thrown? SQLException
                   (migrations/migrate! database
                                        (conj initial {:id "002-broken"
                                                       :sql (str "CREATE TABLE probe (id INTEGER);\n"
                                                                 "--;;\n"
                                                                 "INSERT INTO missing VALUES(1);")}))))
      (is (empty? (sqlite/query! connection ["SELECT name FROM sqlite_master WHERE name = 'probe'"])))
      (is (= [{:id "001-initial"}]
             (sqlite/query! connection ["SELECT id FROM schema_migration"])))
      (is (= ["002-broken"]
             (migrations/migrate! database
                                  (conj initial {:id "002-broken" :sql "CREATE TABLE probe (id INTEGER);"})))))))
