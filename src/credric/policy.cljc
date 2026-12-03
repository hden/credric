(ns credric.policy
  (:require
   [credric.domain :as domain]))

(defn declared-subject-types
  "Return the [subject-type subject-relation] pairs declared on the target relation."
  [model {:keys [target relation]}]
  (get-in model [:relations [(:type target) relation]] #{}))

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

(defn evaluator [model relationships]
  (let [by-relation (group-by (juxt :target :relation) relationships)]
    (fn [{:keys [principal resource permission]}]
      (let [rule-for #(get-in model [:permissions [(:type %) permission]])
            edges (fn [target relations]
                    (mapcat #(get by-relation [target %]) relations))]
        (reachable? resource
                    (fn [target]
                      (boolean (some #(subject-matches? by-relation principal %)
                                     (edges target (:direct (rule-for target))))))
                    (fn [target]
                      (keep (fn [{:keys [subject subject-relation]}]
                              (when-not subject-relation subject))
                            (edges target (:inherit (rule-for target))))))))))

(defn allowed? [model relationships query]
  ((evaluator model relationships) query))

(defn- declared-key? [value]
  (and (keyword? value) (some? (domain/qualified-id value))))

(defn- pair? [value]
  (and (sequential? value) (= 2 (count value))))

(defn- declaration-key? [value]
  (and (pair? value) (every? declared-key? value)))

(defn- key-collection? [value]
  (or (set? value) (sequential? value)))

(defn model-error
  "Validate the declaration shape and its references before evaluating the model."
  [{:keys [relations permissions] :or {relations {} permissions {}} :as model}]
  (cond
    (not (and (map? model) (map? relations) (map? permissions)))
    (domain/anomaly :incorrect :invalid-model "Relations and permissions must be maps.")

    (not-every? (fn [[key subjects]]
                  (and (declaration-key? key) (key-collection? subjects)
                       (every? (fn [subject]
                                 (and (pair? subject)
                                      (let [[kind relation] subject]
                                        (and (declared-key? kind)
                                             (or (nil? relation)
                                                 (and (declared-key? relation)
                                                      (contains? relations [kind relation])))))))
                               subjects)))
                relations)
    (domain/anomaly :incorrect :invalid-model "Relations must declare valid subject kinds and subject sets.")

    (not-every? (fn [[key rule]]
                  (and (declaration-key? key) (map? rule)
                       (every? (fn [[mode names]]
                                 (and (#{:direct :inherit} mode) (key-collection? names)
                                      (every? #(contains? relations [(first key) %]) names)))
                               rule)))
                permissions)
    (domain/anomaly :incorrect :invalid-model "Permission rules must reference declared relations.")))

(defn compatibility-error [model relationships admits-relationship?]
  (when-let [incompatible (some #(when-not (admits-relationship? model %) %) relationships)]
    (assoc (domain/anomaly :conflict :incompatible-model "The model would invalidate an active relationship.")
      :credric.error/relationship incompatible)))
