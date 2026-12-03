(ns credric.test-data.turso
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [credric.adapter.turso.core :as turso]
   [credric.schema-docs :as schema])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(defn- with-tenant-file [run]
  (let [directory (.toFile (Files/createTempDirectory "credric-turso-" (make-array FileAttribute 0)))]
    (try
      (run (io/file directory "tenant.db"))
      (finally
        (doseq [file (reverse (file-seq directory))]
          (io/delete-file file))))))

(def ^:private schema-image
  (delay
    (with-tenant-file
      (fn [file]
        (schema/create-database! {:database-file file})
        (Files/readAllBytes (.toPath file))))))

(defn- indexed-search? [detail]
  (boolean (re-find #"^SEARCH .+ USING (?:(?:COVERING )?INDEX .+|INTEGER PRIMARY KEY) \(.+\)$" detail)))

(defn- recursive-worktable-scan? [detail worktable]
  (when worktable
    (let [[scan table & suffix] (str/split detail #" +")]
      (and (= "SCAN" scan) (= worktable table)
           (or (empty? suffix) (and (= 2 (count suffix)) (= "AS" (first suffix))))))))

(defn- check-query-plan! [{:keys [sql worktable plan]}]
  (let [details (mapv :detail plan)
        recursive? (some #{"RECURSIVE STEP"} details)
        invalid-access (remove #(or (indexed-search? %)
                                    (and recursive? (recursive-worktable-scan? % worktable)))
                               (filter #(re-find #"^(SCAN|SEARCH|MULTI-INDEX OR) " %) details))]
    (when (or (seq invalid-access) (not-any? indexed-search? details))
      (throw (ex-info (str "Query must seek through an index:\n" sql "\n"
                           (str/join "\n" details))
                      {:plan details :invalid-access (vec invalid-access)})))))

(defn with-query-budget [query-count {:keys [max-queries run]}]
  (let [before (query-count)
        result (run)
        actual (- (query-count) before)]
    (when (> actual max-queries)
      (throw (ex-info (str "Query budget exceeded: " actual " reads, maximum " max-queries)
                      {:actual actual :max-queries max-queries})))
    result))

(defn with-tenant-db
  "Give a test its own real TursoDB and inspect every read through its query API."
  [{:keys [run]}]
  (with-tenant-file
    (fn [file]
      (with-open [output (io/output-stream file)]
        (.write output ^bytes @schema-image))
      (let [queries (atom 0)]
        (turso/with-connection
          {:database-file file
           :inspect-query (fn [query]
                            (swap! queries inc)
                            (check-query-plan! query))
           :run (fn [connection]
                  (run {:connection connection :query-count #(deref queries)}))})))))
