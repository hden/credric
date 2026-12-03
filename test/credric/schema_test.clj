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

(defn- insert-audit! [execute! id created-at actor]
  (execute! {:insert-into :transaction
             :columns [:id :created_at :actor_ref]
             :values [[id created-at actor]]}))

(defn- insert-link! [execute! [id target-kind target relation subject-kind subject subject-relation]]
  (let [property (str id "-property")]
    (execute!
      {:insert-into :relationship
       :columns [:id :authorization_model_id :target_kind_key :target_ref :relation_key
                 :subject_kind_key :subject_ref :subject_relation_key :created_at]
       :values [[id "model" target-kind [:json_array "example.com" target] relation
                 subject-kind [:json_array "example.com" subject] subject-relation "now"]]})
    (execute!
      {:insert-into :relationship_property
       :columns [:id :relationship_id :authorization_model_id :guarded_by_property_id :created_at :created_by_transaction_id]
       :values [[property id "model" "model-property" "now" "put"]]})
    (execute! {:update :relationship
               :set {:current_property_id property}
               :where [:= :id id]})))

(def ^:private ancestors-query
  {:with-recursive
   [[[:ancestors {:columns [:kind :ref]}]
     {:union
      [{:values [["docs/report" [:json_array "example.com" "report"]]]}
       {:select [:r.subject_kind_key :r.subject_ref]
        :from [[:ancestors :a]]
        :join [[:relationship :r] [:and
                                   [:= :r.target_kind_key :a.kind]
                                   [:= :r.target_ref :a.ref]]]
        :where [:and
                [:= :r.authorization_model_id "model"]
                [:= :r.relation_key "docs/parent"]
                [:= :r.subject_relation_key ""]
                [:is-not :r.current_property_id nil]]}]}]]
   :select [[[:json_extract :ref "$[1]"] :ref]]
   :from [:ancestors]})

(def ^:private members-query
  {:with-recursive
   [[[:subjects {:columns [:kind :ref :relation]}]
     {:union
      [{:values [["team/group" [:json_array "example.com" "parent"] "team/member"]]}
       {:select [:r.subject_kind_key :r.subject_ref :r.subject_relation_key]
        :from [[:subjects :s]]
        :join [[:relationship :r] [:and
                                   [:= :r.target_kind_key :s.kind]
                                   [:= :r.target_ref :s.ref]
                                   [:= :r.relation_key :s.relation]]]
        :where [:and
                [:<> :s.relation ""]
                [:= :r.authorization_model_id "model"]
                [:is-not :r.current_property_id nil]]}]}]]
   :select [[[:json_extract :ref "$[1]"] :ref]]
   :from [:subjects]
   :where [:= :relation ""]})

(defn- insert-model! [execute! id]
  (execute! {:insert-into :authorization_model
             :columns [:id :created_at]
             :values [[id "now"]]})
  (execute! {:insert-into :authorization_model_property
             :columns [:id :authorization_model_id :definition_json :created_at :created_by_transaction_id]
             :values [[(str id "-property") id "{}" "now" "put"]]}))

(deftest current-and-guard-pointers-stay-with-their-owners
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection]}]
       (let [execute! #(turso/execute! connection {:statement %})]
         (turso/with-write-transaction! connection
           {:run
            (fn [transaction]
              (let [execute! #(turso/execute! transaction {:statement %})]
                (insert-audit! execute! "put" "now" "editor")
                (insert-model! execute! "model")
                (insert-model! execute! "other")
                (insert-link! execute! ["first" "docs/report" "report" "docs/parent" "docs/folder" "folder" ""])
                (insert-link! execute! ["second" "docs/report" "another" "docs/parent" "docs/folder" "folder" ""])))})
         (testing "an atom's current property belongs to that atom"
           (is (rejected?
                 #(execute! {:update :relationship
                             :set {:current_property_id "second-property"}
                             :where [:= :id "first"]})))
           (is (rejected?
                 #(execute! {:update :authorization_model
                             :set {:current_property_id "other-property"}
                             :where [:= :id "model"]}))))
         (testing "a relationship property is guarded by a property of its own authorization model"
           (is (rejected?
                 #(execute! {:insert-into :relationship_property
                             :columns [:id :relationship_id :authorization_model_id :guarded_by_property_id
                                       :created_at :created_by_transaction_id]
                             :values [["bad-guard" "first" "model" "other-property" "now" "put"]]}))))))}))

(deftest hierarchy-uses-active-relationship-properties-without-reference-rows
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection query-count]}]
       (let [query (fn [statement] (turso/query connection {:statement statement}))
             reachable (fn [statement worktable]
                         (test-data/with-query-budget query-count
                           {:max-queries 1
                            :run #(into #{} (map :ref)
                                        (turso/query connection {:statement statement :worktable worktable}))}))]
         (turso/with-write-transaction! connection
           {:run
            (fn [transaction]
              (let [execute! #(turso/execute! transaction {:statement %})]
                (insert-audit! execute! "put" "now" "editor's account")
                (insert-model! execute! "model")
                (doseq [link [["report-parent" "docs/report" "report" "docs/parent" "docs/folder" "folder" ""]
                              ["folder-parent" "docs/folder" "folder" "docs/parent" "docs/folder" "root" ""]
                              ["parent-cycle" "docs/folder" "root" "docs/parent" "docs/folder" "folder" ""]
                              ["member-set" "team/group" "parent" "team/member" "team/group" "child" "team/member"]
                              ["group-cycle" "team/group" "child" "team/member" "team/group" "parent" "team/member"]
                              ["member" "team/group" "child" "team/member" "id/user" "aya" ""]]]
                  (insert-link! execute! link))))})
         (is (= #{"report" "folder" "root"} (reachable ancestors-query "ancestors")))
         (is (= #{"aya"} (reachable members-query "subjects")))
         (is (empty? (query {:union-all
                             [{:select [:target_ref]
                               :from [:reference]
                               :where [:and [:= :target_kind "resource"]
                                       [:= :target_ref [:json_array "example.com" "report"]]]}
                              {:select [:target_ref]
                               :from [:reference]
                               :where [:and [:= :target_kind "principal"]
                                       [:= :target_ref [:json_array "example.com" "aya"]]]}]})))
         (turso/with-write-transaction! connection
           {:run
            (fn [transaction]
              (let [execute! #(turso/execute! transaction {:statement %})]
                (insert-audit! execute! "revoke" "later" "revoker")
                (execute! {:insert-into :relationship_tombstone
                           :columns [:id :relationship_id :created_at :created_by_transaction_id]
                           :values [["folder-removed" "folder-parent" "later" "revoke"]
                                    ["member-removed" "member" "later" "revoke"]]})
                (execute! {:update :relationship
                           :set {:current_property_id nil}
                           :where [:in :id ["folder-parent" "member"]]})))})
         (is (= #{"report" "folder"} (reachable ancestors-query "ancestors")))
         (is (empty? (reachable members-query "subjects")))
         (testing "revocation leaves both the grant and its tombstone attributable"
           (is (= [{:actor_ref "editor's account"}]
                  (query {:select [:t.actor_ref]
                          :from [[:relationship_property :p]]
                          :join [[:transaction :t] [:= :t.id :p.created_by_transaction_id]]
                          :where [:= :p.relationship_id "folder-parent"]})))
           (is (= [{:actor_ref "revoker"}]
                  (query {:select [:t.actor_ref]
                          :from [[:relationship_tombstone :p]]
                          :join [[:transaction :t] [:= :t.id :p.created_by_transaction_id]]
                          :where [:= :p.relationship_id "folder-parent"]}))))))}))

(deftest rejected-write-leaves-neither-state-nor-audit-entry
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection]}]
       (let [query #(turso/query connection {:statement %})]
         (is (rejected?
               (fn []
                 (turso/with-write-transaction! connection
                   {:run (fn [transaction]
                           (let [execute! #(turso/execute! transaction {:statement %})]
                             (insert-audit! execute! "put" "now" "editor")
                             (insert-model! execute! "model")
                             (execute! {:update :authorization_model
                                        :set {:current_property_id "missing"}
                                        :where [:= :id "model"]})))}))))
         (is (empty? (query {:select [:id] :from [:authorization_model] :where [:= :id "model"]})))
         (is (empty? (query {:select [:id] :from [:transaction] :where [:= :id "put"]})))))}))

(deftest model-property-rejects-malformed-json
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection]}]
       (let [execute! #(turso/execute! connection {:statement %})]
         (insert-audit! execute! "put" "now" "editor")
         (execute! {:insert-into :authorization_model
                    :columns [:id :created_at]
                    :values [["model" "now"]]})
         (let [error (anomaly-data
                       #(execute! {:insert-into :authorization_model_property
                                   :columns [:id :authorization_model_id :definition_json :created_at :created_by_transaction_id]
                                   :values [["bad-definition" "model" "not-json" "now" "put"]]}))]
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
                           (insert-audit! #(turso/execute! transaction {:statement %}) "rejected" "now" "editor")
                           (throw failure))})
                 (catch AssertionError caught
                   caught))))
         (turso/with-write-transaction! connection
           {:run (fn [transaction]
                   (insert-audit! #(turso/execute! transaction {:statement %}) "accepted" "now" "editor"))})
         (is (= [{:id "accepted"}]
                (turso/query connection
                  {:statement {:select [:id]
                               :from [:transaction]
                               :where [:in :id ["accepted" "rejected"]]}})))))}))
