(ns credric.schema-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [cognitect.anomalies :as-alias anomaly]
   [credric.adapter.turso.core :as turso]
   [credric.test-data.turso :as test-data]))

(defn- anomaly-data [run]
  (try
    (run)
    nil
    (catch clojure.lang.ExceptionInfo failure
      (ex-data failure))))

(defn- rejected? [run]
  (= ::anomaly/incorrect (::anomaly/category (anomaly-data run))))

(defn- insert-link! [execute! [id target-kind target relation subject-kind subject subject-relation]]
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

(defn- insert-model! [execute! id]
  (execute! ["INSERT INTO authorization_model (id, created_at) VALUES (?, 'now')" id])
  (execute! ["INSERT INTO authorization_model_property
                 (id, authorization_model_id, definition_json, created_at, created_by_transaction_id)
             VALUES (?, ?, '{}', 'now', 'put')" (str id "-property") id]))

(deftest current-and-guard-pointers-stay-with-their-owners
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection]}]
       (turso/with-write-transaction! connection
         {:run
          (fn [transaction]
            (let [execute! #(turso/execute! transaction {:statement %})]
              (execute! ["INSERT INTO \"transaction\" (id, created_at, actor_ref) VALUES ('put', 'now', 'editor')"])
              (insert-model! execute! "model")
              (insert-model! execute! "other")
              (insert-link! execute! ["first" "docs/report" "report" "docs/parent" "docs/folder" "folder" ""])
              (insert-link! execute! ["second" "docs/report" "another" "docs/parent" "docs/folder" "folder" ""])))})
       (testing "an atom's current property belongs to that atom"
         (is (rejected?
               #(turso/execute! connection
                  {:statement ["UPDATE relationship SET current_property_id = 'second-property' WHERE id = 'first'"]})))
         (is (rejected?
               #(turso/execute! connection
                  {:statement ["UPDATE authorization_model SET current_property_id = 'other-property' WHERE id = 'model'"]}))))
       (testing "a relationship property is guarded by a property of its own authorization model"
         (is (rejected?
               #(turso/execute! connection
                  {:statement ["INSERT INTO relationship_property
                                  (id, relationship_id, authorization_model_id, guarded_by_property_id,
                                   created_at, created_by_transaction_id)
                                VALUES ('bad-guard', 'first', 'model', 'other-property', 'now', 'put')"]})))))}))

(deftest hierarchy-uses-active-relationship-properties-without-reference-rows
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection query-count]}]
       (let [query (fn [statement] (turso/query connection {:statement statement}))
             reachable (fn [sql worktable]
                         (test-data/with-query-budget query-count
                           {:max-queries 1
                            :run #(into #{} (map :ref)
                                        (turso/query connection {:statement [sql] :worktable worktable}))}))]
         (turso/with-write-transaction! connection
           {:run
            (fn [transaction]
              (let [execute! #(turso/execute! transaction {:statement %})]
                (execute! ["INSERT INTO \"transaction\" (id, created_at, actor_ref) VALUES ('put', 'now', 'editor')"])
                (insert-model! execute! "model")
                (doseq [link [["report-parent" "docs/report" "report" "docs/parent" "docs/folder" "folder" ""]
                              ["folder-parent" "docs/folder" "folder" "docs/parent" "docs/folder" "root" ""]
                              ["parent-cycle" "docs/folder" "root" "docs/parent" "docs/folder" "folder" ""]
                              ["member-set" "team/group" "parent" "team/member" "team/group" "child" "team/member"]
                              ["group-cycle" "team/group" "child" "team/member" "team/group" "parent" "team/member"]
                              ["member" "team/group" "child" "team/member" "id/user" "aya" ""]]]
                  (insert-link! execute! link))))})
         (is (= #{"report" "folder" "root"} (reachable ancestors-sql "ancestors")))
         (is (= #{"aya"} (reachable members-sql "subjects")))
         (is (empty? (query ["SELECT target_ref FROM reference
                              WHERE target_kind = 'resource' AND target_ref = json_array('example.com', 'report')
                              UNION ALL
                              SELECT target_ref FROM reference
                              WHERE target_kind = 'principal' AND target_ref = json_array('example.com', 'aya')"])))
         (turso/with-write-transaction! connection
           {:run
            (fn [transaction]
              (let [execute! #(turso/execute! transaction {:statement %})]
                (execute! ["INSERT INTO \"transaction\" (id, created_at, actor_ref) VALUES ('revoke', 'later', 'revoker')"])
                (execute! ["INSERT INTO relationship_tombstone (id, relationship_id, created_at, created_by_transaction_id)
                            VALUES ('folder-removed', 'folder-parent', 'later', 'revoke'),
                                   ('member-removed', 'member', 'later', 'revoke')"])
                (execute! ["UPDATE relationship SET current_property_id = NULL WHERE id IN ('folder-parent', 'member')"])))})
         (is (= #{"report" "folder"} (reachable ancestors-sql "ancestors")))
         (is (empty? (reachable members-sql "subjects")))
         (testing "revocation leaves both the grant and its tombstone attributable"
           (is (= [{:actor_ref "editor"}]
                  (query ["SELECT t.actor_ref FROM relationship_property p
                            JOIN \"transaction\" t ON t.id = p.created_by_transaction_id
                           WHERE p.relationship_id = 'folder-parent'"])))
           (is (= [{:actor_ref "revoker"}]
                  (query ["SELECT t.actor_ref FROM relationship_tombstone p
                            JOIN \"transaction\" t ON t.id = p.created_by_transaction_id
                           WHERE p.relationship_id = 'folder-parent'"]))))))}))

(deftest rejected-write-leaves-neither-state-nor-audit-entry
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection]}]
       (is (rejected?
             (fn []
               (turso/with-write-transaction! connection
                 {:run (fn [transaction]
                         (let [execute! #(turso/execute! transaction {:statement %})]
                           (execute! ["INSERT INTO \"transaction\" (id, created_at, actor_ref) VALUES ('put', 'now', 'editor')"])
                           (insert-model! execute! "model")
                           (execute! ["UPDATE authorization_model SET current_property_id = 'missing' WHERE id = 'model'"])))}))))
       (is (empty? (turso/query connection {:statement ["SELECT id FROM authorization_model WHERE id = ?" "model"]})))
       (is (empty? (turso/query connection {:statement ["SELECT id FROM \"transaction\" WHERE id = ?" "put"]}))))}))

(deftest model-property-rejects-malformed-json
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection]}]
       (let [execute! #(turso/execute! connection {:statement %})]
         (execute! ["INSERT INTO \"transaction\" (id, created_at, actor_ref) VALUES ('put', 'now', 'editor')"])
         (execute! ["INSERT INTO authorization_model (id, created_at) VALUES ('model', 'now')"])
         (let [error (anomaly-data
                       #(execute! ["INSERT INTO authorization_model_property
                                       (id, authorization_model_id, definition_json, created_at, created_by_transaction_id)
                                     VALUES ('bad-definition', 'model', ?, 'now', 'put')" "not-json"]))]
           (is (= ::anomaly/incorrect (::anomaly/category error)))
           (is (string? (::anomaly/message error))))))}))

(deftest callback-error-rolls-back-before-the-next-write
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection]}]
       (let [failure (AssertionError. "rejected by callback")]
         (is (identical?
               failure
               (try
                 (turso/with-write-transaction! connection
                   {:run (fn [transaction]
                           (turso/execute! transaction
                             {:statement ["INSERT INTO \"transaction\" (id, created_at, actor_ref)
                                           VALUES ('rejected', 'now', 'editor')"]})
                           (throw failure))})
                 (catch AssertionError caught
                   caught))))
         (turso/with-write-transaction! connection
           {:run (fn [transaction]
                   (turso/execute! transaction
                     {:statement ["INSERT INTO \"transaction\" (id, created_at, actor_ref)
                                   VALUES ('accepted', 'now', 'editor')"]}))})
         (is (= [{:id "accepted"}]
                (turso/query connection
                  {:statement ["SELECT id FROM \"transaction\" WHERE id IN ('accepted', 'rejected')"]})))))}))
