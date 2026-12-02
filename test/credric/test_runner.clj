(ns credric.test-runner
  (:require [clojure.test :as test]
            [credric.core-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (test/run-tests 'credric.core-test)]
    (shutdown-agents)
    (when (pos? (+ fail error))
      (System/exit 1))))
