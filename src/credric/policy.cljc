(ns credric.policy)

(defn compatible-relationship?
  "The model lists allowed [subject-type subject-relation] pairs per relation."
  [model {:keys [target relation subject subject-relation]}]
  (contains? (get-in model [:relations [(:type target) relation]] #{})
             [(:type subject) subject-relation]))

(defn- reachable?
  "Traverse reference nodes with a visited set, including when a graph has cycles."
  [start matches? neighbors]
  (loop [pending [start], visited #{}]
    (if-let [node (peek pending)]
      (cond
        (contains? visited node) (recur (pop pending) visited)
        (matches? node) true
        :else (recur (into (pop pending) (neighbors node))
                     (conj visited node)))
      false)))

(defn- subject-matches? [by-relation principal tuple]
  (reachable? [(:subject tuple) (:subject-relation tuple)]
              (fn [[subject relation]]
                (and (nil? relation) (= principal subject)))
              (fn [[subject relation]]
                (when relation
                  (map (juxt :subject :subject-relation)
                       (get by-relation [subject relation]))))))

(defn allowed?
  "Evaluate direct grants, subject sets and declared permission inheritance."
  [model relationships {:keys [principal resource permission]}]
  (let [by-relation (group-by (juxt :target :relation) relationships)
        rule-for #(get-in model [:permissions [(:type %) permission]])
        edges (fn [resource relations]
                (mapcat #(get by-relation [resource %]) relations))]
    (reachable? resource
                (fn [target]
                  (boolean (some #(subject-matches? by-relation principal %)
                                 (edges target (:direct (rule-for target))))))
                (fn [target]
                  (keep (fn [{:keys [subject subject-relation]}]
                          (when-not subject-relation subject))
                        (edges target (:inherit (rule-for target))))))))
