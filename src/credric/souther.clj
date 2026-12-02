(ns credric.souther
  (:import [credric.model.relationship AnyGeneration AppendTombstone AppendVersion
            AtGeneration Decide EnsureAbsent EnsurePresent GenerationExhausted
            GenerationMismatch Head NoChange]))

(def ^:private decision (Decide/of))

(defn decide-relationship
  "Convert portable inputs to Souther values and return a portable outcome."
  [generation present? operation expected-generation]
  (let [head (.getOrThrow (.decode (Head/decoder)
                                   {"generation" generation "present" present?}))
        intent (case operation :put EnsurePresent/INSTANCE :delete EnsureAbsent/INSTANCE)
        expectation (if (some? expected-generation)
                      (.getOrThrow (.decode (AtGeneration/decoder)
                                            {"generation" expected-generation}))
                      AnyGeneration/INSTANCE)
        result (.apply ^Decide decision head intent expectation)]
    (cond
      (instance? NoChange result) {:kind :no-change}
      (instance? GenerationMismatch result) {:kind :generation-mismatch}
      (instance? GenerationExhausted result) {:kind :generation-exhausted}
      (instance? AppendVersion result)
      {:kind :attributes :generation (.value (.generation ^AppendVersion result))}
      (instance? AppendTombstone result)
      {:kind :tombstone :generation (.value (.generation ^AppendTombstone result))}
      :else (throw (ex-info "Unknown Souther result" {:type (type result)})))))
