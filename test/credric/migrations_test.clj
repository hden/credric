(ns credric.migrations-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [credric.db :as db]
   [credric.migrations :as migrations])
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
      (with-open [first-tenant (db/connect (file "first.db"))
                  second-tenant (db/connect (file "second.db"))]
        (doseq [connection [first-tenant second-tenant]]
          (let [database (db/capabilities connection)]
            (is (= ["001-initial"] (migrations/migrate! database)))
            (is (= [] (migrations/migrate! database)))
            (is (= [{:id "001-initial"}]
                   (db/query! connection ["SELECT id FROM schema_migration ORDER BY position"])))
            (is (= [{:name "relationship"}]
                   (db/query! connection ["SELECT name FROM sqlite_schema WHERE name = 'relationship'"])))
            (is (empty? (db/query! connection
                          ["SELECT name FROM sqlite_schema
                                       WHERE name IN ('tenant', 'tenant_property', 'external_annotation',
                                                      'external_annotation_property')"])))
            (is (empty? (db/query! connection ["PRAGMA foreign_key_check"])))))))))

(deftest divergent-ledger-stops-migrations
  (with-tenant-files
    (fn [file]
      (with-open [connection (db/connect (file "tenant.db"))]
        (let [database (db/capabilities connection)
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
      (with-open [connection (db/connect (file "tenant.db"))]
        (let [database (db/capabilities connection)
              initial (migrations/bundled-migrations)]
          (migrations/migrate! database initial)
          (is (thrown? SQLException
                       (migrations/migrate! database
                                            (conj initial {:id "002-broken"
                                                           :sql (str "CREATE TABLE probe (id INTEGER);\n"
                                                                     "--;;\n"
                                                                     "INSERT INTO missing VALUES(1);")}))))
          (is (empty? (db/query! connection ["SELECT name FROM sqlite_schema WHERE name = 'probe'"])))
          (is (= [{:id "001-initial"}]
                 (db/query! connection ["SELECT id FROM schema_migration ORDER BY position"])))
          (is (= ["002-broken"]
                 (migrations/migrate! database
                                      (conj initial {:id "002-broken" :sql "CREATE TABLE probe (id INTEGER);"})))))))))

(defn- insert-link! [execute! id target-kind target relation subject-kind subject subject-relation]
  (let [property (str id "-property")]
    (execute!
      ["INSERT INTO relationship (id, authorization_model_id, target_kind_key, target_ref, relation_key,
                                   subject_kind_key, subject_ref, subject_relation_key, created_at)
        VALUES (?, 'model', ?, json_array('example.com', ?), ?, ?, json_array('example.com', ?), ?, 'now')"
       id target-kind target relation subject-kind subject subject-relation])
    (execute!
      ["INSERT INTO relationship_property
          (id, relationship_id, authorization_model_id, guarded_by_property_id, created_at, created_by_transaction_id)
        VALUES (?, ?, 'model', 'model-property', 'now', 'put')" property id])
    (execute! ["UPDATE relationship SET current_property_id = ? WHERE id = ?" property id])))

(def ^:private ancestors-sql
  "WITH RECURSIVE ancestors(kind, ref) AS (
     VALUES ('docs/report', json_array('example.com', 'report'))
     UNION
     SELECT r.subject_kind_key, r.subject_ref
       FROM ancestors a
       JOIN relationship r ON r.target_kind_key = a.kind AND r.target_ref = a.ref
      WHERE r.authorization_model_id = 'model' AND r.relation_key = 'docs/parent'
        AND r.subject_relation_key = '' AND r.current_property_id IS NOT NULL
   )
   SELECT json_extract(ref, '$[1]') AS ref FROM ancestors")

(def ^:private members-sql
  "WITH RECURSIVE subjects(kind, ref, relation) AS (
     VALUES ('team/group', json_array('example.com', 'parent'), 'team/member')
     UNION
     SELECT r.subject_kind_key, r.subject_ref, r.subject_relation_key
       FROM subjects s
       JOIN relationship r ON r.target_kind_key = s.kind AND r.target_ref = s.ref
        AND r.relation_key = s.relation
      WHERE s.relation <> '' AND r.authorization_model_id = 'model'
        AND r.current_property_id IS NOT NULL
   )
   SELECT json_extract(ref, '$[1]') AS ref FROM subjects WHERE relation = ''")

(deftest hierarchy-uses-active-relationship-properties-without-reference-rows
  (with-tenant-files
    (fn [file]
      (with-open [connection (db/connect (file "hierarchy.db"))]
        (let [{:keys [with-write-transaction] :as database} (db/capabilities connection)
              reachable #(into #{} (map :ref) (db/query! connection [%]))]
          (migrations/migrate! database)
          (with-write-transaction
            (fn [{:keys [execute!]}]
              (execute! ["INSERT INTO \"transaction\" (id, created_at, actor_ref) VALUES ('put', 'now', 'system')"])
              (execute! ["INSERT INTO authorization_model (id, created_at) VALUES ('model', 'now')"])
              (execute! ["INSERT INTO authorization_model_property
                             (id, authorization_model_id, definition_json, created_at, created_by_transaction_id)
                           VALUES ('model-property', 'model', '{}', 'now', 'put')"])
              (doseq [link [["report-parent" "docs/report" "report" "docs/parent" "docs/folder" "folder" ""]
                            ["folder-parent" "docs/folder" "folder" "docs/parent" "docs/folder" "root" ""]
                            ["parent-cycle" "docs/folder" "root" "docs/parent" "docs/folder" "folder" ""]
                            ["member-set" "team/group" "parent" "team/member" "team/group" "child" "team/member"]
                            ["group-cycle" "team/group" "child" "team/member" "team/group" "parent" "team/member"]
                            ["member" "team/group" "child" "team/member" "id/user" "aya" ""]]]
                (apply insert-link! execute! link))))
          (is (= #{"report" "folder" "root"} (reachable ancestors-sql)))
          (is (= #{"aya"} (reachable members-sql)))
          (is (empty? (db/query! connection ["SELECT target_ref FROM reference"])))
          (is (thrown? SQLException
                       (db/execute! connection
                                    ["UPDATE relationship SET current_property_id = 'member-property' WHERE id = 'folder-parent'"])))
          (with-write-transaction
            (fn [{:keys [execute!]}]
              (execute! ["INSERT INTO \"transaction\" (id, created_at, actor_ref) VALUES ('revoke', 'later', 'system')"])
              (execute! ["INSERT INTO relationship_tombstone (id, relationship_id, created_at, created_by_transaction_id)
                           VALUES ('folder-removed', 'folder-parent', 'later', 'revoke'),
                                  ('member-removed', 'member', 'later', 'revoke')"])
              (execute! ["UPDATE relationship SET current_property_id = NULL WHERE id IN ('folder-parent', 'member')"])))
          (is (= #{"report" "folder"} (reachable ancestors-sql)))
          (is (empty? (reachable members-sql))))))))
