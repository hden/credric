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
             :columns [:id :created-at :actor-ref]
             :values [[id created-at actor]]}))

(defn- insert-link! [execute! [id target-kind target relation subject-kind subject subject-relation]]
  (let [property (str id "-property")]
    (execute!
      {:insert-into :relationship
       :columns [:id :authorization-model-id :target-kind-key :target-ref :relation-key
                 :subject-kind-key :subject-ref :subject-relation-key :created-at]
       :values [[id "model" target-kind [:json_array "example.com" target] relation
                 subject-kind [:json_array "example.com" subject] subject-relation "now"]]})
    (execute!
      {:insert-into :relationship-property
       :columns [:id :relationship-id :authorization-model-id :guarded-by-property-id :created-at :created-by-transaction-id]
       :values [[property id "model" "model-property" "now" "put"]]})
    (execute! {:update :relationship
               :set {:current-property-id property}
               :where [:= :id id]})))

(def ^:private ancestors-query
  {:with-recursive
   [[[:ancestors {:columns [:kind :ref]}]
     {:union
      [{:values [["docs/report" [:json_array "example.com" "report"]]]}
       {:select [:r.subject-kind-key :r.subject-ref]
        :from [[:ancestors :a]]
        :join [[:relationship :r] [:and
                                   [:= :r.target-kind-key :a.kind]
                                   [:= :r.target-ref :a.ref]]]
        :where [:and
                [:= :r.authorization-model-id "model"]
                [:= :r.relation-key "docs/parent"]
                [:= :r.subject-relation-key ""]
                [:is-not :r.current-property-id nil]]}]}]]
   :select [[[:json_extract :ref "$[1]"] :ref]]
   :from [:ancestors]})

(def ^:private members-query
  {:with-recursive
   [[[:subjects {:columns [:kind :ref :relation]}]
     {:union
      [{:values [["team/group" [:json_array "example.com" "parent"] "team/member"]]}
       {:select [:r.subject-kind-key :r.subject-ref :r.subject-relation-key]
        :from [[:subjects :s]]
        :join [[:relationship :r] [:and
                                   [:= :r.target-kind-key :s.kind]
                                   [:= :r.target-ref :s.ref]
                                   [:= :r.relation-key :s.relation]]]
        :where [:and
                [:<> :s.relation ""]
                [:= :r.authorization-model-id "model"]
                [:is-not :r.current-property-id nil]]}]}]]
   :select [[[:json_extract :ref "$[1]"] :ref]]
   :from [:subjects]
   :where [:= :relation ""]})

(defn- insert-model! [execute! id]
  (execute! {:insert-into :authorization-model
             :columns [:id :created-at]
             :values [[id "now"]]})
  (execute! {:insert-into :authorization-model-property
             :columns [:id :authorization-model-id :definition-json :created-at :created-by-transaction-id]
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
                             :set {:current-property-id "second-property"}
                             :where [:= :id "first"]})))
           (is (rejected?
                 #(execute! {:update :authorization-model
                             :set {:current-property-id "other-property"}
                             :where [:= :id "model"]}))))
         (testing "a relationship property is guarded by a property of its own authorization model"
           (is (rejected?
                 #(execute! {:insert-into :relationship-property
                             :columns [:id :relationship-id :authorization-model-id :guarded-by-property-id
                                       :created-at :created-by-transaction-id]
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
                             [{:select [:target-ref]
                               :from [:reference]
                               :where [:and [:= :target-kind "resource"]
                                       [:= :target-ref [:json_array "example.com" "report"]]]}
                              {:select [:target-ref]
                               :from [:reference]
                               :where [:and [:= :target-kind "principal"]
                                       [:= :target-ref [:json_array "example.com" "aya"]]]}]})))
         (turso/with-write-transaction! connection
           {:run
            (fn [transaction]
              (let [execute! #(turso/execute! transaction {:statement %})]
                (insert-audit! execute! "revoke" "later" "revoker")
                (execute! {:insert-into :relationship-tombstone
                           :columns [:id :relationship-id :created-at :created-by-transaction-id]
                           :values [["folder-removed" "folder-parent" "later" "revoke"]
                                    ["member-removed" "member" "later" "revoke"]]})
                (execute! {:update :relationship
                           :set {:current-property-id nil}
                           :where [:in :id ["folder-parent" "member"]]})))})
         (is (= #{"report" "folder"} (reachable ancestors-query "ancestors")))
         (is (empty? (reachable members-query "subjects")))
         (testing "revocation leaves both the grant and its tombstone attributable"
           (is (= [{:actor-ref "editor's account"}]
                  (query {:select [:t.actor-ref]
                          :from [[:relationship-property :p]]
                          :join [[:transaction :t] [:= :t.id :p.created-by-transaction-id]]
                          :where [:= :p.relationship-id "folder-parent"]})))
           (is (= [{:actor-ref "revoker"}]
                  (query {:select [:t.actor-ref]
                          :from [[:relationship-tombstone :p]]
                          :join [[:transaction :t] [:= :t.id :p.created-by-transaction-id]]
                          :where [:= :p.relationship-id "folder-parent"]}))))))}))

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
                             (execute! {:update :authorization-model
                                        :set {:current-property-id "missing"}
                                        :where [:= :id "model"]})))}))))
         (is (empty? (query {:select [:id] :from [:authorization-model] :where [:= :id "model"]})))
         (is (empty? (query {:select [:id] :from [:transaction] :where [:= :id "put"]})))))}))

(deftest model-property-rejects-malformed-json
  (test-data/with-tenant-db
    {:run
     (fn [{:keys [connection]}]
       (let [execute! #(turso/execute! connection {:statement %})]
         (insert-audit! execute! "put" "now" "editor")
         (execute! {:insert-into :authorization-model
                    :columns [:id :created-at]
                    :values [["model" "now"]]})
         (let [error (anomaly-data
                       #(execute! {:insert-into :authorization-model-property
                                   :columns [:id :authorization-model-id :definition-json :created-at :created-by-transaction-id]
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

(deftest ragtime-recognizes-an-applied-migration
  (test-data/with-tenant-db
    {:run (fn [{:keys [connection]}]
            (let [applied #(turso/query connection
                             {:statement {:select [:id :created-at]
                                          :from [:ragtime-migrations]
                                          :where [:= :id "001-init"]}})
                  before (applied)]
              (is (= ["001-init"] (mapv :id before)))
              (turso/migrate! connection {:resource-directory "migrations"})
              (is (= before (applied)))))}))
