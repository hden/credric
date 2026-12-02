(ns credric.test-runner
  (:require [clojure.test :as test]
            [credric.core-test]
            [credric.id-test]
            [credric.migrations-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (test/run-tests 'credric.core-test 'credric.id-test 'credric.migrations-test)]
    (shutdown-agents)
    (when (pos? (+ fail error))
      (System/exit 1))))
