(ns credric.schema-docs
  (:require
   [credric.db :as db]
   [credric.migrations :as migrations]))

(defn -main [database-file]
  (with-open [connection (db/connect database-file)]
    (migrations/migrate! (db/capabilities connection))
    (db/execute! connection ["PRAGMA wal_checkpoint(TRUNCATE)"])))
