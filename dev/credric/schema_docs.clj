(ns credric.schema-docs
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [credric.adapter.turso.core :as turso]))

(defn create-database!
  "Load the initial schema into a fresh TursoDB and checkpoint it before closing."
  [{:keys [database-file]}]
  (let [ddl        (slurp (io/resource "migrations/init.sql") :encoding "UTF-8")
        statements (str/split ddl #"(?m)^--;;[ \t]*$")]
    (turso/with-connection
      {:database-file database-file
       :run (fn [connection]
              (turso/with-write-transaction! connection
                {:run (fn [transaction]
                        (doseq [statement statements]
                          (turso/execute! transaction {:statement {:raw (str/trim statement)}})))})
              (turso/execute! connection {:statement {:raw "PRAGMA wal_checkpoint(TRUNCATE)"}}))})))

(defn -main [database-file]
  (create-database! {:database-file database-file}))
