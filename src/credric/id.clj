(ns credric.id
  (:import
   (com.github.f4b6a3.ulid Ulid UlidFactory)))

(defn monotonic-generator
  "Return a thread-safe ULID generator with monotonic allocation order."
  ([] (monotonic-generator #(System/currentTimeMillis)))
  ([millis]
   (let [factory (UlidFactory/newInstance)
         last-id (volatile! nil)]
     (fn []
       (locking factory
         (let [timestamp (long (millis))
               ^Ulid previous @last-id
               id (if (and previous (<= timestamp (.getTime previous)))
                    (let [next-id (.increment previous)]
                      (when (not= (.getTime previous) (.getTime next-id))
                        (throw (ex-info "ULID randomness exhausted" {:timestamp (.getTime previous)})))
                      next-id)
                    (.create factory timestamp))]
           (vreset! last-id id)
           (str id)))))))

(def ^:private process-generator (monotonic-generator))

(defn new-id []
  (process-generator))
