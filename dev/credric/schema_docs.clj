(ns credric.schema-docs
  (:require
   [credric.migrations :as migrations]
   [credric.turso :as turso]))

(defn -main [database-file]
  (with-open [connection (turso/connect database-file)]
    (migrations/migrate! (turso/capabilities connection))
    (turso/execute! connection ["PRAGMA wal_checkpoint(TRUNCATE)"])))
