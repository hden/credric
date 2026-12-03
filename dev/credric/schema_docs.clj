(ns credric.schema-docs
  (:require
   [credric.adapter.turso.core :as turso]))

(defn create-database!
  "Apply migrations to a TursoDB and checkpoint it before closing."
  [{:keys [database-file]}]
  (turso/with-connection
    {:database-file database-file
     :run (fn [connection]
            (turso/migrate! connection {:resource-directory "migrations"})
            (turso/execute! connection {:statement {:raw "PRAGMA wal_checkpoint(TRUNCATE)"}}))}))

(defn -main [database-file]
  (create-database! {:database-file database-file}))
