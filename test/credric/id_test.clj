(ns credric.id-test
  (:require [clojure.test :refer [deftest is]]
            [credric.id :as id])
  (:import [com.github.f4b6a3.ulid Ulid]))

(deftest ulids-increase-with-a-fixed-or-receding-clock
  (let [clock (atom 1000000)
        generate (id/monotonic-generator #(deref clock))
        first-id (generate)
        same-tick (generate)
        clock-reset (do (reset! clock 900000) (generate))
        later (do (reset! clock 1000001) (generate))
        ids [first-id same-tick clock-reset later]]
    (is (every? #(re-matches #"[0-7][0-9A-HJKMNP-TV-Z]{25}" %) ids))
    (is (= ids (sort (distinct ids))))
    (is (= [1000000 1000000 1000000 1000001]
           (mapv #(.getTime (Ulid/from %)) ids)))))

(deftest concurrent-allocations-are-unique
  (let [generate (id/monotonic-generator (constantly 1000000))
        results (mapv deref (mapv (fn [_] (future (vec (repeatedly 20 generate)))) (range 8)))
        ids (mapcat identity results)]
    (is (= 160 (count (set ids))))
    (is (every? (fn [batch] (= batch (sort batch))) results))))
