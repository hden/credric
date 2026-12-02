(ns credric.migrations-test
  (:require
   [clojure.data.json :as json]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [credric.core :as credric]
   [credric.migrations :as migrations]
   [credric.turso :as turso]
   [honey.sql :as sql])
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
            (is (= ["001-initial" "002-atomic-records" "003-identifier-vocabulary" "004-authorization-model" "005-target-property" "006-atomic-state" "007-metadata-snapshot"] (migrations/migrate! database)))
            (is (= [] (migrations/migrate! database)))
            (is (= [{:id "001-initial"} {:id "002-atomic-records"} {:id "003-identifier-vocabulary"} {:id "004-authorization-model"} {:id "005-target-property"} {:id "006-atomic-state"} {:id "007-metadata-snapshot"}]
                   (turso/query! connection ["SELECT id FROM schema_migration ORDER BY position"])))
            (is (= [{:name "relationship"}]
                   (turso/query! connection ["SELECT name FROM sqlite_schema WHERE name = 'relationship'"])))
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
                                            (conj initial {:id "008-broken"
                                                           :sql (str "CREATE TABLE probe (id INTEGER);\n"
                                                                     "--;;\n"
                                                                     "INSERT INTO missing VALUES(1);")}))))
          (is (empty? (turso/query! connection ["SELECT name FROM sqlite_schema WHERE name = 'probe'"])))
          (is (= [{:id "001-initial"} {:id "002-atomic-records"} {:id "003-identifier-vocabulary"} {:id "004-authorization-model"} {:id "005-target-property"} {:id "006-atomic-state"} {:id "007-metadata-snapshot"}]
                 (turso/query! connection ["SELECT id FROM schema_migration ORDER BY position"])))
          (is (= ["008-broken"]
                 (migrations/migrate! database
                                      (conj initial {:id "008-broken" :sql "CREATE TABLE probe (id INTEGER);"})))))))))

(deftest atomic-records-upgrade-preserves-existing-write-history
  (with-tenant-files
    (fn [file]
      (with-open [connection (turso/connect (file "tenant.db"))]
        (let [database (turso/capabilities connection)
              migrations (migrations/bundled-migrations)
              query! (partial turso/query! connection)
              execute! (partial turso/execute! connection)]
          (is (= ["001-initial"] (migrations/migrate! database (subvec migrations 0 1))))
          (doseq [sql ["INSERT INTO tenant VALUES (1, 'acme')"
                       "INSERT INTO operation_transaction (transaction_id, actor_ref, recorded_at) VALUES ('apply', 'aya', '2026-01-01'), ('revoke', 'aya', '2026-01-02')"
                       "INSERT INTO authorization_model (model_id) VALUES ('docs')"
                       "INSERT INTO model_revision VALUES ('docs', 1, '{}', 'apply')"
                       "INSERT INTO model_activation VALUES ('docs', 1, 1, 'apply')"
                       "UPDATE authorization_model SET active_revision=1, generation=1"
                       "INSERT INTO relationship (relationship_id, model_id, target_type, target_ref, relation_name, subject_type, subject_ref) VALUES ('active', 'docs', 'docs/report', '42', 'docs/editor', 'identity/user', 'aya'), ('revoked', 'docs', 'docs/report', '43', 'docs/editor', 'identity/user', 'aya')"
                       "INSERT INTO relationship_version VALUES ('active', 1, 'attributes', 'apply'), ('revoked', 1, 'attributes', 'apply'), ('revoked', 2, 'tombstone', 'revoke')"
                       "UPDATE relationship SET generation=1, current_generation=1 WHERE relationship_id='active'"
                       "UPDATE relationship SET generation=2 WHERE relationship_id='revoked'"
                       "INSERT INTO metadata_entry (entry_id, target_kind, target_key, scope, owner_key, entry_kind, key_name) VALUES ('label', 'resource', '42', 'app', 'app-a', 'label', 'docs/color')"
                       "INSERT INTO metadata_version VALUES ('label', 1, 'attributes', '\"red\"', 'apply')"
                       "INSERT INTO metadata_entry (entry_id, target_kind, target_key, scope, owner_key, entry_kind, key_name) VALUES
                          ('removed', 'resource', '42', 'app', 'app-b', 'label', 'docs/color'),
                          ('user-color', 'resource', '42', 'user', 'aya', 'label', 'docs/color'),
                          ('nullable', 'resource', '42', 'system', 'system', 'attribute', 'docs/note'),
                          ('ref-only', 'resource', 'unregistered', 'app', 'app-a', 'label', 'docs/color')"
                       "INSERT INTO metadata_version VALUES ('removed', 1, 'attributes', '\"red\"', 'apply'),
                          ('removed', 2, 'tombstone', NULL, 'revoke'),
                          ('user-color', 1, 'attributes', '\"blue\"', 'apply'),
                          ('nullable', 1, 'attributes', 'null', 'apply'),
                          ('ref-only', 1, 'attributes', '\"red\"', 'apply')"
                       "UPDATE metadata_entry SET generation=1, current_generation=1 WHERE entry_id <> 'removed'"
                       "UPDATE metadata_entry SET generation=2 WHERE entry_id = 'removed'"
                       "INSERT INTO idempotency_receipt (actor_ref, idempotency_key, intent_json, outcome_json, transaction_id, expires_at) VALUES ('aya', 'applied', '{}', '{\"generation\":1}', 'apply', '2026-02-01'), ('aya', 'no-op', '{}', '{\"generation\":2}', NULL, '2026-02-01')"]]
            (execute! [sql]))
          (is (= ["002-atomic-records" "003-identifier-vocabulary"]
                 (migrations/migrate! database (subvec migrations 0 3))))
          (testing "the rename also applies to a populated tenant already at migration 003"
            (execute! ["INSERT INTO data_model_tombstone VALUES ('tombstone', 'docs', 2, '2026-01-02', 'revoke')"])
            (is (= ["004-authorization-model"] (migrations/migrate! database (subvec migrations 0 4))))
            (is (= [{:authorization_model_id "docs" :revision 1 :generation 1}]
                   (query! ["SELECT a.authorization_model_id, p.revision, a.generation
                             FROM authorization_model_activation a
                             JOIN authorization_model_property p ON p.id = a.authorization_model_property_id
                               AND p.authorization_model_id = a.authorization_model_id"])))
            (is (= [{:authorization_model_id "docs" :revision 2 :created_by_transaction_id "revoke"}]
                   (query! ["SELECT authorization_model_id, revision, created_by_transaction_id FROM authorization_model_tombstone"])))
            (is (= [{:authorization_model_id "docs"}]
                   (query! ["SELECT DISTINCT authorization_model_id FROM relationship"])))
            (is (empty? (query! ["SELECT name FROM sqlite_schema WHERE name GLOB 'data_model*'"])))
            (is (thrown? SQLException
                         (execute! ["UPDATE relationship SET authorization_model_id = 'missing' WHERE id = 'active'"]))))
          (is (= ["005-target-property" "006-atomic-state" "007-metadata-snapshot"] (migrations/migrate! database)))
          (is (= [{:id "acme"}] (query! ["SELECT id FROM tenant"])))
          (is (= [{:definition_json "{}" :created_by_transaction_id "apply"}]
                 (query! ["SELECT p.definition_json, p.created_by_transaction_id FROM authorization_model d JOIN authorization_model_property p ON p.id = d.current_property_id"])))
          (is (= [{:id "active" :created_by_transaction_id "apply" :guarded_by_property_id nil}]
                 (query! ["SELECT r.id, p.created_by_transaction_id, p.guarded_by_property_id
                           FROM relationship r JOIN relationship_property p ON p.id = r.current_property_id"])))
          (is (= [{:relationship_id "revoked" :created_by_transaction_id "revoke"}]
                 (query! ["SELECT relationship_id, created_by_transaction_id FROM relationship_tombstone"])))
          (is (= [{:id "apply" :changed 1}]
                 (query! (sql/format {:select [:id :changed]
                                      :from [:transaction]
                                      :where [:= :idempotency_key "applied"]}
                                     {:quoted true}))))
          (is (= [{:changed 0 :result_relationship_property_id nil :created_at nil}]
                 (query! ["SELECT changed, result_relationship_property_id, created_at FROM \"transaction\" WHERE idempotency_key = ?" "no-op"])))
          (is (thrown? SQLException
                       (execute! ["UPDATE relationship SET current_property_id = (SELECT current_property_id FROM relationship WHERE id = 'active') WHERE id = 'revoked'"])))
          (is (= [{:target_kind_key "docs/report" :relation_key "docs/editor"
                   :subject_kind_key "identity/user" :subject_relation_key ""}]
                 (query! ["SELECT target_kind_key, relation_key, subject_kind_key, subject_relation_key
                           FROM relationship WHERE id = 'active'"])))
          (testing "live snapshots and original key edits are retained"
            (let [rows (query! ["SELECT a.target_ref, p.metadata_json FROM external_annotation a
                                 JOIN external_annotation_property p ON p.id = a.current_property_id
                                 ORDER BY a.target_ref"])]
              (is (= ["42" "unregistered"] (mapv :target_ref rows)))
              (is (= #{["" "app" "app-a" "label" "docs/color" "red"]
                       ["" "user" "aya" "label" "docs/color" "blue"]
                       ["" "system" "system" "attribute" "docs/note" nil]}
                     (set (json/read-str (:metadata_json (first rows)))))))
            (let [archive (-> (query! ["SELECT legacy_audit_json FROM \"transaction\" WHERE id = 'revoke'"])
                              first :legacy_audit_json json/read-str)]
              (is (= [{"target_kind" "resource" "target_ref" "42" "scope" "app" "owner_ref" "app-b"
                       "kind" "label" "key" "docs/color" "order" 2 "value_json" nil
                       "created_at" "2026-01-02"}] (get archive "annotations")))))
          (is (empty? (query! ["SELECT name FROM sqlite_schema WHERE name LIKE 'legacy_%'
                                OR name IN ('idempotency_receipt', 'write_transaction', 'target_property',
                                            'target_property_current', 'authorization_model_activation')"])))
          (is (empty? (query! ["PRAGMA foreign_key_check"]))))))))

(deftest accepted-replays-use-the-original-property-after-upgrade
  (with-tenant-files
    (fn [file]
      (let [db-file (file "from-005.db")
            property-id "01ARZ3NDEKTSV4RRFFQ69G5FAV"
            actor {:type :id/user :authority "oidc.example" :id "aya"}
            relationship {:target {:type :docs/report :authority "docs.example" :id "42"}
                          :relation :docs/editor :subject actor}
            fields {"target_type_id" "docs/report" "target_ref" "[\"docs.example\",\"42\"]"
                    "subject_type_id" "id/user" "subject_ref" "[\"oidc.example\",\"aya\"]"
                    "relation_id" "docs/editor" "subject_relation_id" ""}
            caller {:actor actor}
            command {:relationship relationship :operation :put}]
        (with-open [connection (turso/connect db-file)]
          (migrations/migrate! (turso/capabilities connection) (subvec (migrations/bundled-migrations) 0 5))
          (let [execute! (partial turso/execute! connection)]
            (execute! ["INSERT INTO tenant (id) VALUES ('tenant')"])
            (doseq [[id operation changed generation expected recorded]
                    [["put" "put" 1 1 0 "2026-01-01"]
                     ["noop" "put" 0 1 1 "2026-01-02"]
                     ["remove" "delete" 1 2 1 "2026-01-03"]]]
              (execute! ["INSERT INTO \"transaction\" (id, actor_ref, idempotency_key, intent_json, changed, generation, created_at)
                          VALUES (?, ?, ?, ?, ?, ?, ?)"
                         id (json/write-str ["id/user" "oidc.example" "aya"]) id
                         (json/write-str [operation fields expected]) changed generation recorded]))
            (execute! ["INSERT INTO authorization_model (id) VALUES ('docs')"])
            (execute! ["INSERT INTO authorization_model_property
                        (id, authorization_model_id, revision, definition_json, created_at, created_by_transaction_id)
                        VALUES ('policy', 'docs', 1, ?, '2026-01-01', 'put')"
                       "{\"relations\":[[\"docs/report\",\"docs/editor\",[[\"id/user\",null]]]],\"permissions\":[]}"])
            (execute! ["UPDATE authorization_model SET current_property_id = 'policy', generation = 1"])
            (execute! ["INSERT INTO relationship
                        (id, authorization_model_id, target_type_id, target_ref, relation_id, subject_type_id,
                         subject_ref, subject_relation_id, generation)
                        VALUES ('grant', 'docs', 'docs/report', ?, 'docs/editor', 'id/user', ?, '', 2)"
                       (get fields "target_ref") (get fields "subject_ref")])
            (execute! ["INSERT INTO relationship_property VALUES (?, 'grant', 1, '2026-01-01', 'put')" property-id])
            (execute! ["INSERT INTO relationship_tombstone VALUES ('tombstone', 'grant', 2, '2026-01-03', 'remove')"])))
        (with-open [tenant (turso/open! db-file {:tenant-id "tenant"})]
          (is (= {:property-id property-id :transaction-id "put" :changed? true :replayed? true}
                 (credric/write! tenant caller (assoc command :idempotency-key "put" :expected-property-id nil))))
          (is (= {:property-id property-id :changed? false :replayed? true}
                 (credric/write! tenant caller (assoc command :idempotency-key "noop" :expected-property-id property-id))))
          (is (= {:property-id nil :transaction-id "remove" :changed? true :replayed? true}
                 (credric/write! tenant caller (assoc command :operation :delete :idempotency-key "remove"
                                                 :expected-property-id property-id))))
          (is (= [property-id "tombstone"] (mapv :id (credric/history tenant relationship)))))))))
