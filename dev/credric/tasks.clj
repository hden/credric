(ns credric.tasks
  (:require
   [babashka.fs :as fs]
   [babashka.process :refer [shell]]))

(def clojure-paths ["src" "test" "dev" "bb.edn" "deps.edn" "resources/migrations.edn"])

(defn lint []
  (apply shell "clj-kondo" "--lint" clojure-paths)
  (apply shell "npm" "exec" "--offline" "--" "standard-clj" "check" clojure-paths)
  nil)

(defn format-clojure []
  (apply shell "npm" "exec" "--offline" "--" "standard-clj" "fix" clojure-paths)
  nil)

(defn- model-sources []
  (sort (map str (fs/glob "model" "**.sou"))))

(defn model []
  (apply shell "souther" "compile" "--adequacy" "all" "--warnings" "error"
         "-d" "target/souther" (model-sources))
  nil)

(defn- schema-diagram []
  (let [dir (fs/create-temp-dir {:prefix "credric-erd-"})]
    (try
      (let [database (str (fs/path dir "tenant.sqlite"))]
        (shell "clojure" "-M:schema-db" database)
        (let [{:keys [out]} (shell {:out :string} "tbls" "out" "--sort" "-t" "mermaid"
                                   (str "sqlite://" database))]
          (str "# Tenant database ERD\n\n"
               "Generated from the SQL migrations by `bb erd`.\n\n"
               "```mermaid\n" out "```\n")))
      (finally (fs/delete-tree dir)))))

(defn erd [check?]
  (let [path "docs/erd.md"
        generated (schema-diagram)]
    (if check?
      (when-not (and (fs/exists? path) (= generated (slurp path)))
        (throw (ex-info "The ERD is out of date. Run bb erd and commit docs/erd.md." {})))
      (spit path generated))))

(defn install-hooks []
  (let [{:keys [out]} (shell {:out :string :continue true}
                        "git" "config" "--get" "core.hooksPath")
        current (.trim out)]
    (when-not (contains? #{"" ".githooks"} current)
      (throw (ex-info "Git already has a hooks path. Chain the Credric hooks from that directory."
                      {:hooks-path current})))
    (shell "git" "config" "--local" "core.hooksPath" ".githooks")
    nil))
