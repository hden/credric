(ns credric.schema-docs
  (:require
   [credric.migrations :as migrations]
   [credric.sqlite :as sqlite])
  (:import
   (java.sql DriverManager)))

(defn -main [database-file]
  (with-open [connection (DriverManager/getConnection (str "jdbc:sqlite:" database-file))]
    (sqlite/execute! connection ["PRAGMA foreign_keys = ON"])
    (migrations/migrate! (sqlite/capabilities connection))))
