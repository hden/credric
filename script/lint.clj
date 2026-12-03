(require '[babashka.fs :as fs]
         '[babashka.process :refer [shell]]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn- jdbc-outside-adapter? [{:keys [filename class call]}]
  (and (re-find #"^(java\.sql|javax\.sql|tech\.turso)\." class)
       (not (str/starts-with? filename "src/credric/adapter/turso/"))
       ;; The integration tests assert failures returned by the real driver.
       (not (and (str/starts-with? filename "test/")
                 (= "java.sql.SQLException" class)
                 (not call)))))

(defn- check-jdbc-boundary! [opts paths]
  (let [config {:skip-lint true
                :output {:format :edn}
                :analysis {:java-class-usages true}}
        {:keys [analysis]} (-> (apply shell (assoc opts :out :string)
                                      "clj-kondo" "--config" (pr-str config) "--lint" paths)
                               :out edn/read-string)
        violations (filter jdbc-outside-adapter? (:java-class-usages analysis))]
    (when (seq violations)
      (binding [*out* *err*]
        (doseq [{:keys [filename row col class]} (sort-by (juxt :filename :row :col) violations)]
          (println (str filename ":" row ":" col ": error: " class
                        " belongs in src/credric/adapter/turso/"))))
      (System/exit 1))))

(let [mode (first *command-line-args*)
      root (str/trim (:out (shell {:out :string} "git" "rev-parse" "--show-toplevel")))
      opts {:dir root}
      paths (->> (:out (shell (assoc opts :out :string) "git" "ls-files"
                              "--cached" "--others" "--exclude-standard" "-z"))
                 (#(str/split % #"\u0000"))
                 (filter #(and (re-find #"\.(clj[cs]?|edn)$" %) (fs/regular-file? (fs/path root %))))
                 distinct
                 sort
                 vec)]
  (when-not (or (nil? mode) (= "fix" mode))
    (throw (ex-info "Use no arguments to check, or fix to format." {:mode mode})))
  (when (seq paths)
    (when-not mode
      (apply shell opts "clj-kondo" "--lint" paths)
      (check-jdbc-boundary! opts paths))
    (apply shell opts "npm" "exec" "--offline" "--" "standard-clj" (or mode "check") paths)))
