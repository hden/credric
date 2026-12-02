(ns credric.tasks
  (:require
   [babashka.fs :as fs]
   [babashka.process :refer [shell]]
   [clojure.set :as set]
   [clojure.string :as str]))

(def clojure-paths ["src" "test" "dev" "bb.edn" "deps.edn" "tests.edn" "resources/migrations.edn"])

(defn lint []
  (apply shell "clj-kondo" "--lint" clojure-paths)
  (apply shell "npm" "exec" "--offline" "--" "standard-clj" "check" clojure-paths)
  nil)

(defn format-clojure []
  (apply shell "npm" "exec" "--offline" "--" "standard-clj" "fix" clojure-paths)
  nil)

(defn- model-sources []
  (sort (map str (fs/glob "model" "**/*.sou"))))

(defn model []
  (apply shell "souther" "compile" "--adequacy" "all" "--warnings" "error"
         "-d" "target/souther" (model-sources))
  nil)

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

(defn install-hooks []
  (let [{:keys [out]} (shell {:out :string :continue true}
                        "git" "config" "--get" "core.hooksPath")
        current (.trim out)]
    (when-not (contains? #{"" ".githooks"} current)
      (throw (ex-info "Git already has a hooks path. Chain the Credric hooks from that directory."
                      {:hooks-path current})))
    (shell "git" "config" "--local" "core.hooksPath" ".githooks")
    nil))
