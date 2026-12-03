(ns credric.migrations-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [credric.migrations :as migrations]
   [credric.turso :as turso])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.sql SQLException)))

(defn- with-tenant-files [f]
  (let [directory (.toFile (Files/createTempDirectory "credric-turso-" (make-array FileAttribute 0)))]
    (try
      (f #(str (io/file directory %)))
      (finally
        (doseq [file (reverse (file-seq directory))]
          (io/delete-file file))))))

(deftest per-tenant-migrations-are-repeatable
  (with-tenant-files
    (fn [file]
      (with-open [first-tenant (turso/connect (file "first.db"))
                  second-tenant (turso/connect (file "second.db"))]
        (doseq [connection [first-tenant second-tenant]]
          (let [database (turso/capabilities connection)]
            (is (= ["001-initial"] (migrations/migrate! database)))
            (is (= [] (migrations/migrate! database)))
            (is (= [{:id "001-initial"}]
                   (turso/query! connection ["SELECT id FROM schema_migration ORDER BY position"])))
            (is (= [{:name "relationship"}]
                   (turso/query! connection ["SELECT name FROM sqlite_schema WHERE name = 'relationship'"])))
            (is (empty? (turso/query! connection
                          ["SELECT name FROM sqlite_schema
                                       WHERE name IN ('tenant', 'tenant_property', 'external_annotation',
                                                      'external_annotation_property')"])))
            (is (empty? (turso/query! connection ["PRAGMA foreign_key_check"])))))))))

(deftest divergent-ledger-stops-migrations
  (with-tenant-files
    (fn [file]
      (with-open [connection (turso/connect (file "tenant.db"))]
        (let [database (turso/capabilities connection)
              initial (migrations/bundled-migrations)]
          (migrations/migrate! database initial)
          (testing "editing an applied migration is refused"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Migration history differs"
                                  (migrations/migrate! database
                                                       (update-in initial [0 :sql] str "\n-- changed\n")))))
          (testing "an older binary refuses a newer ledger"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Migration history differs"
                                  (migrations/migrate! database [])))))))))

(deftest invalid-statement-rolls-back-schema-and-ledger
  (with-tenant-files
    (fn [file]
      (with-open [connection (turso/connect (file "tenant.db"))]
        (let [database (turso/capabilities connection)
              initial (migrations/bundled-migrations)]
          (migrations/migrate! database initial)
          (is (thrown? SQLException
                       (migrations/migrate! database
                                            (conj initial {:id "002-broken"
                                                           :sql (str "CREATE TABLE probe (id INTEGER);\n"
                                                                     "--;;\n"
                                                                     "INSERT INTO missing VALUES(1);")}))))
          (is (empty? (turso/query! connection ["SELECT name FROM sqlite_schema WHERE name = 'probe'"])))
          (is (= [{:id "001-initial"}]
                 (turso/query! connection ["SELECT id FROM schema_migration ORDER BY position"])))
          (is (= ["002-broken"]
                 (migrations/migrate! database
                                      (conj initial {:id "002-broken" :sql "CREATE TABLE probe (id INTEGER);"})))))))))
