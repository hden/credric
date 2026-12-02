(ns credric.memory
  (:require
   [credric.id :as id])
  (:import
   (java.time Instant)))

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
     :new-id id/new-id}))
