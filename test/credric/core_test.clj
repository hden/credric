(ns credric.core-test
  (:require
   [clojure.data.json :as json]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [credric.core :as credric]
   [credric.turso :as turso])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(def model
  {:relations {[:docs/group :docs/member] #{[:id/user nil] [:docs/group :docs/member]}
               [:docs/folder :docs/editor] #{[:id/user nil] [:docs/group :docs/member]}
               [:docs/folder :docs/parent] #{[:docs/folder nil]}
               [:docs/report :docs/parent] #{[:docs/folder nil]}}
   :permissions {[:docs/report :docs/edit] {:inherit #{:docs/parent}}
                 [:docs/folder :docs/edit] {:direct #{:docs/editor} :inherit #{:docs/parent}}}})

(def ^:dynamic *baseline* nil)
(def ^:dynamic *tenant-file* nil)

(defn- with-temp-directory [f]
  (let [directory (.toFile (Files/createTempDirectory "credric-core-" (make-array FileAttribute 0)))]
    (try
      (f directory)
      (finally
        (doseq [file (reverse (file-seq directory))]
          (io/delete-file file))))))

(defn- with-baseline [f]
  (with-temp-directory
    (fn [directory]
      (let [file (io/file directory "baseline.db")]
        (with-open [_tenant (turso/open! file {:model model})])
        ;; Copy the database only after all writes have been checkpointed and it is closed.
        (with-open [connection (turso/connect file)]
          (turso/query! connection ["PRAGMA wal_checkpoint(TRUNCATE)"]))
        (binding [*baseline* file]
          (f))))))

(defn- with-tenant-copy [f]
  (with-temp-directory
    (fn [directory]
      (let [file (io/file directory "tenant.db")]
        (io/copy *baseline* file)
        (binding [*tenant-file* file]
          (f))))))

(use-fixtures :once with-baseline)
(use-fixtures :each with-tenant-copy)

(defn- open-tenant []
  (turso/open! *tenant-file*))

(defn ref-value [type authority id]
  {:type type :authority authority :id id})

(def aya (ref-value :id/user "https://identity.example/" "aya"))
(def other-aya (assoc aya :authority "https://other-identity.example/"))
(def finance (ref-value :docs/group "docs.example" "finance"))
(def nested (ref-value :docs/group "docs.example" "nested"))
(def folder (ref-value :docs/folder "docs.example" "monthly"))
(def report (ref-value :docs/report "docs.example" "42"))
(def actor {:actor aya})

(def membership {:target finance :relation :docs/member :subject aya})
(def grant {:target folder :relation :docs/editor :subject finance
            :subject-relation :docs/member})
(def parent {:target report :relation :docs/parent :subject folder})
(def query {:principal aya :resource report :permission :docs/edit})

(defn command [operation tuple key]
  {:operation operation :relationship tuple :idempotency-key key})

(deftest inherited-permission-with-external-references
  (with-open [tenant (open-tenant)
              another-tenant (turso/open! (io/file (.getParentFile *tenant-file*) "other.db")
                                          {:model model})]
    (is (= {:allowed false} (credric/check tenant query)))
    (doseq [[key tuple] [["member" membership] ["grant" grant] ["parent" parent]]]
      (is (:changed? (credric/write! tenant actor (command :put tuple key)))))
    (is (= {:allowed true} (credric/check tenant query)))
    (is (= [:attributes] (mapv :kind (credric/history tenant membership))))
    (with-open [connection (turso/connect *tenant-file*)]
      (is (empty? (turso/query! connection ["SELECT target_ref FROM reference"]))))
    (is (= {:allowed false} (credric/check another-tenant query)))
    (is (= {:allowed false} (credric/check tenant (assoc query :principal other-aya))))
    (is (:changed? (credric/write! tenant actor (command :delete membership "remove"))))
    (is (= {:allowed false} (credric/check tenant query)))))

(deftest replay-tombstones-and-property-cas
  (with-open [tenant (open-tenant)]
    (let [put (assoc (command :put grant "grant") :expected-property-id nil)
          first-result (credric/write! tenant actor put)
          property-id (:property-id first-result)
          noop (assoc (command :put grant "already-present") :expected-property-id property-id)
          regrant (command :put grant "regrant")
          revoked (command :delete grant "revoke")]
      (is (:changed? first-result))
      (is (re-matches #"[0-7][0-9A-HJKMNP-TV-Z]{25}" (:transaction-id first-result)))
      (is (re-matches #"[0-7][0-9A-HJKMNP-TV-Z]{25}" property-id))
      (is (= {:changed? false :property-id property-id} (credric/write! tenant actor noop)))
      (is (= {:changed? false :property-id property-id} (credric/write! tenant actor regrant)))
      (is (= :credric.error/property-mismatch
             (:credric.error/code (credric/write! tenant actor (assoc put :idempotency-key "present-stale")))))
      (is (= {:changed? true :property-id nil}
             (dissoc (credric/write! tenant actor (assoc revoked :expected-property-id property-id))
                     :transaction-id)))
      (is (= (assoc first-result :replayed? true) (credric/write! tenant actor put)))
      (is (= :credric.error/property-mismatch
             (:credric.error/code (credric/write! tenant actor noop))))
      (with-open [connection (turso/connect *tenant-file*)]
        (is (empty? (turso/query! connection ["SELECT id FROM \"transaction\" WHERE idempotency_key = 'already-present'"]))))
      (is (= :credric.error/idempotency-key-reused
             (:credric.error/code (credric/write! tenant actor (assoc put :operation :delete)))))
      (is (= :credric.error/property-mismatch
             (:credric.error/code (credric/write! tenant actor (assoc noop :idempotency-key "revoked-stale")))))
      (let [history (credric/history tenant grant)]
        (is (= [:attributes :tombstone] (mapv :kind history)))
        (is (= property-id (:id (first history))))
        (is (string? (:guarded-by-property-id (first history))))
        (is (every? #(re-matches #"[0-7][0-9A-HJKMNP-TV-Z]{25}" (:id %)) history))
        (is (every? #(not= (:id %) (:transaction-id %)) history))
        (is (= [aya aya] (mapv #(get-in % [:transaction :actor]) history))))
      (is (:changed? (credric/write! tenant actor regrant))))))

(deftest cycle-and-input-errors
  (with-open [tenant (open-tenant)]
    (let [group-edge (fn [target subject]
                       {:target target :relation :docs/member :subject subject
                        :subject-relation :docs/member})]
      (doseq [[key tuple] [["cycle-a" (group-edge finance nested)]
                           ["cycle-b" (group-edge nested finance)]
                           ["grant" grant]
                           ["parent" parent]]]
        (credric/write! tenant actor (command :put tuple key)))
      (is (= {:allowed false} (credric/check tenant query)))
      (testing "malformed input and model violations use Anomalies"
        (is (= :cognitect.anomalies/incorrect
               (:cognitect.anomalies/category
                 (credric/write! tenant actor {:operation :put :relationship grant}))))
        (is (= :credric.error/relationship-not-in-model
               (:credric.error/code
                 (credric/write! tenant actor (command :put (assoc grant :relation :docs/unknown) "bad")))))))))

(deftest concurrent-retries-produce-one-version
  (with-open [tenant (open-tenant)]
    (let [put (command :put grant "same")
          writes (mapv (fn [_] (future (credric/write! tenant actor put))) (range 12))
          results (mapv deref writes)]
      (is (= 1 (count (set (map :transaction-id results)))))
      (is (= 11 (count (filter :replayed? results))))
      (is (= 1 (count (credric/history tenant grant)))))))

(deftest grant-must-match-the-declared-subject-type
  (with-open [tenant (open-tenant)]
    (let [direct-group (dissoc grant :subject-relation)
          wrong-set (assoc grant :subject-relation :docs/manager)]
      (doseq [[key tuple] [["direct-group" direct-group] ["wrong-set" wrong-set]]]
        (is (= :credric.error/relationship-not-in-model
               (:credric.error/code (credric/write! tenant actor (command :put tuple key)))))
        (is (empty? (credric/history tenant tuple))))
      (is (:changed? (credric/write! tenant actor (command :put grant "members")))))))

(deftest identifiers-reject-format-characters-and-preserve-opaque-unicode
  (with-open [tenant (open-tenant)]
    (doseq [code-point [0x0000 0x0085 0x00A0 0x200B 0x202E 0x2800 0xFE0F 0xE0100]]
      (let [hidden (String. (Character/toChars code-point))]
        (is (= :credric.error/invalid-check
               (:credric.error/code
                 (credric/check tenant (assoc-in query [:principal :id] (str "aya" hidden))))))
        (is (= :credric.error/invalid-write
               (:credric.error/code
                 (credric/write! tenant actor (command :put grant (str "key" hidden))))))))
    (is (= :credric.error/invalid-check
           (:credric.error/code
             (credric/check tenant (assoc-in query [:resource :authority] "docs .example")))))
    (is (= :credric.error/invalid-check
           (:credric.error/code
             (credric/check tenant (assoc-in query [:principal :id] (str (char 0xD800)))))))
    (let [precomposed (assoc aya :id "\u304c")
          decomposed (assoc aya :id "\u304b\u3099")]
      (doseq [[key tuple] [["user" (assoc membership :subject precomposed)]
                           ["grant" grant] ["parent" parent]]]
        (is (:changed? (credric/write! tenant actor (command :put tuple key)))))
      (is (= {:allowed true} (credric/check tenant (assoc query :principal precomposed))))
      (is (= {:allowed false} (credric/check tenant (assoc query :principal decomposed)))))))

(deftest committed-decisions-and-history-survive-reopening
  (let [put (command :put membership "member")
        revoke (command :delete membership "revoke")
        client (ref-value :id/service "https://identity.example/" "import")
        caller (assoc actor :client client)
        first-result
        (with-open [tenant (open-tenant)]
          (doseq [[key tuple] [["grant" grant] ["parent" parent]]]
            (is (:changed? (credric/write! tenant actor (command :put tuple key)))))
          (credric/write! tenant caller put))]
    (with-open [tenant (open-tenant)]
      (is (= {:allowed true} (credric/check tenant query)))
      (is (= (assoc first-result :replayed? true) (credric/write! tenant caller put)))
      (is (:changed? (credric/write! tenant caller revoke))))
    (with-open [tenant (open-tenant)]
      (is (= {:allowed false} (credric/check tenant query)))
      (is (= (assoc first-result :replayed? true) (credric/write! tenant caller put)))
      (let [history (credric/history tenant membership)]
        (is (= [:attributes :tombstone] (mapv :kind history)))
        (is (= [caller caller] (mapv #(select-keys (:transaction %) [:actor :client]) history)))))))

(deftest failure-rolls-back-the-transaction-and-can-be-retried
  (let [put (command :put membership "retry")]
    (with-open [connection (turso/connect *tenant-file*)]
      (turso/execute! connection
                      ["CREATE TRIGGER fail_head BEFORE UPDATE ON relationship BEGIN SELECT RAISE(ABORT, 'test failure'); END"]))
    (with-open [tenant (open-tenant)]
      (is (thrown? java.sql.SQLException (credric/write! tenant actor put)))
      (is (empty? (credric/history tenant membership))))
    (with-open [connection (turso/connect *tenant-file*)]
      (is (empty? (turso/query! connection ["SELECT id FROM relationship"])))
      (is (empty? (turso/query! connection ["SELECT id FROM relationship_property"])))
      (is (empty? (turso/query! connection ["SELECT id FROM \"transaction\" WHERE idempotency_key = 'retry'"])))
      (turso/execute! connection ["DROP TRIGGER fail_head"]))
    (with-open [tenant (open-tenant)]
      (is (:changed? (credric/write! tenant actor put)))
      (is (= 1 (count (credric/history tenant membership)))))))

(deftest weak-references-require-explicit-registration-for-metadata
  (let [app {:actor aya :client (ref-value :id/service "apps.example" "import")}
        other-app (assoc-in app [:client :id] "other")
        external {:kind :resource :ref report}
        relationship {:kind :relationship :relationship membership}
        role {:kind :role :object-kind-key :docs/folder :key :docs/editor}
        permission {:kind :permission :object-kind-key :docs/report :key :docs/edit}
        filter-spec {:scope :app :property-kind :label :key :docs/color :value "blue"}
        patch {:scope :app :property-kind :label :set {:docs/color "blue"}}
        write-on (fn [tenant target id]
                   (credric/patch-metadata! tenant app (assoc patch :target target :idempotency-key id)))
        metadata-on (fn [tenant target]
                      (credric/get-metadata tenant app {:target target :scope :app}))]
    (with-open [tenant (open-tenant)]
      (is (= :credric.error/metadata-target-not-found
             (:credric.error/code (write-on tenant external "annotate-report"))))
      (let [register {:target external :idempotency-key "register-report"}
            accepted (credric/register-reference! tenant app register)]
        (is (:changed? accepted))
        (is (= (assoc accepted :replayed? true) (credric/register-reference! tenant app register)))
        (is (false? (:changed? (credric/register-reference! tenant app (assoc register :idempotency-key "already-registered"))))))
      (let [external-outcome (write-on tenant external "annotate-report")]
        (is (:changed? external-outcome))
        (is (= (assoc external-outcome :replayed? true)
               (write-on tenant external "annotate-report")))
        (is (= {:changed? false} (write-on tenant external "annotation-noop"))))
      (is (= [external] (credric/list-metadata tenant app (assoc filter-spec :kind :resource))))
      (is (empty? (credric/list-metadata tenant other-app (assoc filter-spec :kind :resource))))
      (with-open [connection (turso/connect *tenant-file*)]
        (is (empty? (turso/query! connection ["SELECT id FROM \"transaction\"
                                              WHERE idempotency_key IN ('already-registered', 'annotation-noop')"]))))
      (is (= :credric.error/metadata-target-not-found
             (:credric.error/code (write-on tenant relationship "missing-rel"))))
      (let [grant-result (credric/write! tenant actor (command :put membership "member"))
            guard (:guarded-by-property-id (first (credric/history tenant membership)))]
        (is (:changed? (write-on tenant relationship "annotate-rel")))
        (is (not= (:property-id grant-result) (:property-id (metadata-on tenant relationship))))
        (is (= [guard guard] (mapv :guarded-by-property-id (credric/history tenant membership)))))
      (doseq [[target token] [[role "role"] [permission "permission"] [{:kind :tenant} "tenant"]
                              [{:kind :authorization-model} "model"]]]
        (is (:changed? (write-on tenant target token)))
        (is (= [target] (credric/list-metadata tenant app (assoc filter-spec :kind (:kind target))))))
      (is (= :credric.error/property-mismatch
             (:credric.error/code
               (credric/patch-metadata! tenant app (assoc patch :target external :expected-property-id nil
                                                     :idempotency-key "stale-annotation"))))))
    (with-open [tenant (open-tenant)]
      (is (= "blue" (get-in (metadata-on tenant external) [:metadata :label :docs/color])))
      (is (:changed? (credric/patch-metadata! tenant app (-> patch
                                                           (dissoc :set)
                                                           (assoc :target external :remove [:docs/color]
                                                                  :idempotency-key "remove-color")))))
      (is (empty? (credric/list-metadata tenant app (assoc filter-spec :kind :resource))))
      (let [history (credric/metadata-history tenant app {:target external :scope :app})]
        (is (= [{:docs/color "blue"} {}] (mapv #(get-in % [:metadata :label]) history)))
        (is (= [aya aya] (mapv #(get-in % [:transaction :actor]) history)))))))

(defn- object-address [{:keys [type authority id]}]
  [(subs (str type) 1) (json/write-str [authority id])])

(defn- reachable-addresses [connection statement object]
  (let [[kind-key object-ref] (object-address object)]
    (into #{} (map (juxt :kind_key :object_ref))
          (turso/query! connection [statement kind-key object-ref]))))

(def ^:private ancestors-cte
  "WITH RECURSIVE ancestors(kind_key, object_ref) AS (
       VALUES (?, ?)
       UNION
       SELECT link.subject_kind_key, link.subject_ref
         FROM ancestors a
         JOIN relationship link
           ON link.target_kind_key = a.kind_key AND link.target_ref = a.object_ref
        WHERE link.authorization_model_id = (
                SELECT id FROM authorization_model WHERE current_property_id IS NOT NULL
              )
          AND link.relation_key = 'docs/parent'
          AND link.subject_relation_key = ''
          AND link.current_property_id IS NOT NULL
   )
   SELECT kind_key, object_ref FROM ancestors")

(def ^:private members-cte
  "WITH RECURSIVE subjects(kind_key, object_ref, relation_key) AS (
       VALUES (?, ?, 'docs/member')
       UNION
       SELECT link.subject_kind_key, link.subject_ref, link.subject_relation_key
         FROM subjects s
         JOIN relationship link
           ON link.target_kind_key = s.kind_key AND link.target_ref = s.object_ref
          AND link.relation_key = s.relation_key
        WHERE s.relation_key <> ''
          AND link.authorization_model_id = (
                SELECT id FROM authorization_model WHERE current_property_id IS NOT NULL
              )
          AND link.current_property_id IS NOT NULL
   )
   SELECT kind_key, object_ref FROM subjects WHERE relation_key = ''")

(deftest recursive-ctes-follow-active-parent-links-and-subject-sets
  (with-open [tenant (open-tenant)
              connection (turso/connect *tenant-file*)]
    (let [root (assoc folder :id "root")
          folder-parent (assoc parent :target folder :subject root)
          parent-cycle (assoc parent :target root :subject folder)
          nested-group {:target finance :relation :docs/member
                        :subject nested :subject-relation :docs/member}
          group-cycle (assoc nested-group :target nested :subject finance)
          member (assoc membership :target nested)
          root-grant (assoc grant :target root)]
      (doseq [[key tuple] [["report-parent" parent]
                           ["folder-parent" folder-parent]
                           ["parent-cycle" parent-cycle]
                           ["nested-group" nested-group]
                           ["group-cycle" group-cycle]
                           ["member" member]
                           ["root-grant" root-grant]]]
        (is (:changed? (credric/write! tenant actor (command :put tuple key)))))
      (testing "the two recursive queries terminate on cycles and require no reference registration"
        (is (= (set (map object-address [report folder root]))
               (reachable-addresses connection ancestors-cte report)))
        (is (= #{(object-address aya)}
               (reachable-addresses connection members-cte finance)))
        (is (empty? (turso/query! connection ["SELECT target_ref FROM reference"])))
        (is (= {:allowed true} (credric/check tenant query))))
      (testing "revoking one parent edge or membership removes the inherited path"
        (is (:changed? (credric/write! tenant actor (command :delete folder-parent "remove-parent"))))
        (is (= (set (map object-address [report folder]))
               (reachable-addresses connection ancestors-cte report)))
        (is (= {:allowed false} (credric/check tenant query)))
        (is (:changed? (credric/write! tenant actor (command :put folder-parent "restore-parent"))))
        (is (:changed? (credric/write! tenant actor (command :delete member "remove-member"))))
        (is (empty? (reachable-addresses connection members-cte finance)))
        (is (= {:allowed false} (credric/check tenant query)))))))

(deftest model-preview-and-publication-are-checked-against-live-relationships
  (let [without-inheritance (assoc-in model [:permissions [:docs/report :docs/edit]] {})
        incompatible (assoc-in model [:relations [:docs/folder :docs/editor]] #{[:id/user nil]})
        invalid (assoc-in model [:permissions [:docs/report :docs/edit]] {:direct #{:docs/missing}})
        input {:idempotency-key "publish" :model without-inheritance}
        role {:kind :role :object-kind-key :docs/folder :key :docs/editor}
        published
        (with-open [tenant (open-tenant)
                    connection (turso/connect *tenant-file*)]
          (doseq [[key tuple] [["member" membership] ["grant" grant] ["parent" parent]]]
            (is (:changed? (credric/write! tenant actor (command :put tuple key)))))
          (is (:changed? (credric/patch-metadata! tenant actor
                                                  {:target role :scope :user :property-kind :label
                                                   :set {:docs/label "Editor"} :idempotency-key "label-role"})))
          (let [current (:property-id (credric/current-model tenant))
                grant-model (:guarded-by-property-id (first (credric/history tenant grant)))
                request (assoc input :expected-property-id current)
                rows #(turso/query! connection ["SELECT COUNT(*) AS n FROM \"transaction\""])
                initial-rows (rows)]
            (is (= {:property-id current
                    :checks [{:check query :before true :after false}]}
                   (credric/preview-model tenant (assoc input :checks [query]))))
            (is (= :credric.error/invalid-model
                   (:credric.error/code (credric/publish-model! tenant actor (assoc request :model invalid)))))
            (is (= :credric.error/incompatible-model
                   (:credric.error/code (credric/publish-model! tenant actor (assoc request :model incompatible)))))
            (is (= {:changed? false :property-id current}
                   (credric/publish-model! tenant actor (assoc request :model model))))
            (is (= initial-rows (rows)))
            (is (= {:allowed true} (credric/check tenant query)))
            (let [result (credric/publish-model! tenant actor request)]
              (is (:changed? result))
              (is (= (inc (:n (first initial-rows))) (:n (first (rows)))))
              (is (= grant-model (:guarded-by-property-id (first (credric/history tenant grant)))))
              (is (= :credric.error/property-mismatch
                     (:credric.error/code (credric/publish-model! tenant actor
                                            (assoc request :idempotency-key "stale")))))
              [request result])))]
    (with-open [tenant (open-tenant)]
      (let [[request result] published]
        (is (= without-inheritance (:model (credric/current-model tenant))))
        (is (= "Editor" (get-in (credric/get-metadata tenant actor {:target role :scope :user})
                                [:metadata :label :docs/label])))
        (is (= {:allowed false} (credric/check tenant query)))
        (is (= (assoc result :replayed? true) (credric/publish-model! tenant actor request)))))))

(deftest stored-relationship-filters-and-permission-filtering
  (with-open [tenant (open-tenant)]
    (doseq [[key tuple] [["member" membership] ["grant" grant] ["parent" parent]]]
      (is (:changed? (credric/write! tenant actor (command :put tuple key)))))
    (is (= [grant] (credric/read-relationships tenant {:target folder :subject finance
                                                       :subject-relation :docs/member})))
    (is (= [(assoc membership :subject-relation nil)]
           (credric/read-relationships tenant {:subject aya :subject-relation nil})))
    (is (empty? (credric/read-relationships tenant {:subject other-aya})))
    (let [lookup {:principal aya :permission :docs/edit
                  :candidates [report (assoc report :id "unrelated")]}]
      (is (= [report] (credric/filter-resources tenant lookup)))
      (is (:changed? (credric/write! tenant actor (command :delete membership "remove-member"))))
      (is (empty? (credric/filter-resources tenant lookup)))
      (is (= [grant] (credric/read-relationships tenant {:target folder}))))))
