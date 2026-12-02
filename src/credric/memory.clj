(ns credric.memory
  (:import [java.time Instant]
           [java.util UUID]))

(defn store
  "An in-process reference adapter. Open one store per tenant."
  [model]
  (let [state (atom {:model model})]
    {:read-state #(deref state)
     :transact! (fn [transition]
                  (loop []
                    (let [before @state
                          [after result] (transition before)]
                      (if (compare-and-set! state before after)
                        result
                        (recur)))))
     :now #(str (Instant/now))
     :new-id #(str (UUID/randomUUID))}))
