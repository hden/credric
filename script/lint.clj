(require '[babashka.fs :as fs]
         '[babashka.process :refer [shell]]
         '[clojure.string :as str])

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
      (apply shell opts "clj-kondo" "--lint" paths))
    (apply shell opts "npm" "exec" "--offline" "--" "standard-clj" (or mode "check") paths)))
