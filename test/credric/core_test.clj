(ns credric.core-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [credric.core :as credric]
   [credric.memory :as memory]))

(def model
  {:relations {[:docs/group :docs/member] #{[:id/user nil] [:docs/group :docs/member]}
               [:docs/folder :docs/editor] #{[:id/user nil] [:docs/group :docs/member]}
               [:docs/report :docs/parent] #{[:docs/folder nil]}}
   :permissions {[:docs/report :docs/edit] {:inherit #{:docs/parent}}
                 [:docs/folder :docs/edit] {:direct #{:docs/editor}}}})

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
  (let [tenant (memory/store model)
        another-tenant (memory/store model)]
    (is (= {:allowed false} (credric/check tenant query)))
    (doseq [[key tuple] [["member" membership] ["grant" grant] ["parent" parent]]]
      (is (:changed? (credric/write! tenant actor (command :put tuple key)))))
    (is (= {:allowed true} (credric/check tenant query)))
    (is (= {:allowed false} (credric/check another-tenant query)))
    (is (= {:allowed false} (credric/check tenant (assoc query :principal other-aya))))
    (is (:changed? (credric/write! tenant actor (command :delete membership "remove"))))
    (is (= {:allowed false} (credric/check tenant query)))))

(deftest replay-tombstones-and-generation
  (let [tenant (memory/store model)
        put (command :put grant "grant")
        first-result (credric/write! tenant actor put)]
    (is (:changed? first-result))
    (is (re-matches #"[0-7][0-9A-HJKMNP-TV-Z]{25}" (:transaction-id first-result)))
    (is (= {:changed? false :generation 1}
           (credric/write! tenant actor (command :put grant "already-present"))))
    (is (= :credric.error/generation-mismatch
           (:credric.error/code
             (credric/write! tenant actor
                             (assoc put :idempotency-key "already-present-stale" :expected-generation 0)))))
    (is (:changed? (credric/write! tenant actor (command :delete grant "revoke"))))
    (is (= (assoc first-result :replayed? true) (credric/write! tenant actor put)))
    (is (= {:changed? false :generation 1 :replayed? true}
           (credric/write! tenant actor (command :put grant "already-present"))))
    (is (= :credric.error/idempotency-key-reused
           (:credric.error/code (credric/write! tenant actor (assoc put :operation :delete)))))
    (is (= :credric.error/generation-mismatch
           (:credric.error/code
             (credric/write! tenant actor
                             (assoc put :idempotency-key "stale" :expected-generation 0)))))
    (let [history (credric/history tenant grant)]
      (is (= [:attributes :tombstone] (mapv :kind history)))
      (is (every? #(re-matches #"[0-7][0-9A-HJKMNP-TV-Z]{25}" (:id %)) history))
      (is (every? #(not= (:id %) (:transaction-id %)) history))
      (is (= [aya aya] (mapv #(get-in % [:transaction :actor]) history))))))

(deftest cycle-and-input-errors
  (let [tenant (memory/store model)
        group-edge (fn [target subject]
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
               (credric/write! tenant actor (command :put (assoc grant :relation :docs/unknown) "bad"))))))))

(deftest concurrent-retries-produce-one-version
  (let [tenant (memory/store model)
        put (command :put grant "same")
        writes (mapv (fn [_] (future (credric/write! tenant actor put))) (range 12))
        results (mapv deref writes)]
    (is (= 1 (count (set (map :transaction-id results)))))
    (is (= 11 (count (filter :replayed? results))))
    (is (= 1 (count (credric/history tenant grant))))))

(deftest grant-must-match-the-declared-subject-type
  (let [tenant (memory/store model)
        direct-group (dissoc grant :subject-relation)
        wrong-set (assoc grant :subject-relation :docs/manager)]
    (doseq [[key tuple] [["direct-group" direct-group] ["wrong-set" wrong-set]]]
      (is (= :credric.error/relationship-not-in-model
             (:credric.error/code (credric/write! tenant actor (command :put tuple key)))))
      (is (empty? (credric/history tenant tuple))))
    (is (:changed? (credric/write! tenant actor (command :put grant "members"))))))

(deftest identifiers-reject-format-characters-and-preserve-opaque-unicode
  (let [tenant (memory/store model)]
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
