(ns hooks.credric.adapter-api
  (:require
   [clj-kondo.hooks-api :as api]
   [clojure.string :as str]))

(defn- argument-vectors [forms]
  (let [arities (drop-while #(or (api/string-node? %) (api/map-node? %)) forms)]
    (if (api/vector-node? (first arities))
      [(first arities)]
      (keep #(when (api/list-node? %) (first (:children %))) arities))))

(defn- valid-arguments? [function-name arguments]
  (let [values (api/sexpr arguments)]
    (and (not-any? #{'&} values)
         (if (= 'with-connection function-name)
           (= 1 (count values))
           (<= 1 (count values) 2))
         (or (map? (peek values)) (= 'arg-map (peek values))))))

(defn check-definition [{:keys [node ns]}]
  (when (and (str/starts-with? (str ns) "credric.adapter.turso.")
             (not (api/generated-node? node)))
    (let [[_ name-node & forms] (:children node)
          function-name (api/sexpr name-node)
          attributes (first (drop-while api/string-node? forms))]
      (when-not (or (:private (meta function-name))
                    (and (api/map-node? attributes) (:private (api/sexpr attributes))))
        (doseq [arguments (argument-vectors forms)
                :when (and (api/vector-node? arguments)
                           (not (valid-arguments? function-name arguments)))]
          (api/reg-finding!
            (assoc (meta arguments)
                   :type :credric/adapter-api
                   :message (str ns "/" function-name
                                 (if (= 'with-connection function-name)
                                   " must use [arg-map]"
                                   " must use [arg-map] or [target arg-map]"))))))))
  {:node node})
