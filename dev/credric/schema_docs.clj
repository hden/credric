(ns credric.schema-docs
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [credric.db :as db]))

(defn install-schema!
  "Load the initial schema into a fresh TursoDB for tests or ERD generation."
  [connection]
  (let [ddl (slurp (io/resource "schema.sql") :encoding "UTF-8")
        {:keys [with-write-transaction]} (db/capabilities connection)]
    (with-write-transaction
      (fn [{:keys [execute!]}]
        (doseq [statement (str/split ddl #"(?m)^--;;[ \t]*$")]
          (execute! [(str/trim statement)]))))))

(defn -main [database-file]
  (with-open [connection (db/connect database-file)]
    (install-schema! connection)
    (db/execute! connection ["PRAGMA wal_checkpoint(TRUNCATE)"])))
