(ns credric.db-tasks
  (:require
   [babashka.fs :as fs]
   [babashka.process :refer [shell]]
   [clojure.set :as set]
   [clojure.string :as str]))

(defn- documents [directory]
  (into (sorted-map)
        (for [file (when (fs/directory? directory) (fs/glob directory "**" {:hidden true}))
              :when (fs/regular-file? file)]
          [(str (fs/relativize directory file)) (slurp (str file))])))

(defn- check-documents! [generated checked-in]
  (let [expected (documents generated)
        actual (documents checked-in)
        expected-paths (set (keys expected))
        actual-paths (set (keys actual))
        differences [["Missing" (set/difference expected-paths actual-paths)]
                     ["Unexpected" (set/difference actual-paths expected-paths)]
                     ["Changed" (filter #(not= (expected %) (actual %))
                                        (set/intersection expected-paths actual-paths))]]]
    (when (some (comp seq second) differences)
      (let [details (for [[change paths] differences path (sort paths)]
                      (str change "  " (fs/path checked-in path)))]
        (throw (ex-info (str/join "\n" (cons "Database docs are out of date. Run bb erd and commit docs/db."
                                         details))
                        {}))))))

(defn erd [check?]
  (let [dir (fs/create-temp-dir {:prefix "credric-db-docs-"})
        database (str (fs/path dir "tenant.db"))
        output (fs/path dir "docs")
        destination "docs/db"]
    (try
      (shell "clojure" "-M:schema-db" database)
      (shell (if check? {:out :string} {}) "tbls" "doc" "--sort" "-t" "mermaid"
             (str "sqlite://" database "?mode=ro") (str output))
      (if check?
        (check-documents! output destination)
        (do
          (when (fs/exists? destination) (fs/delete-tree destination))
          (fs/copy-tree output destination)))
      (finally (fs/delete-tree dir)))))
