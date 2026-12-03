(ns credric.test-data.turso
  (:require
   [clojure.java.io :as io]
   [credric.adapter.turso.core :as turso]
   [credric.schema-docs :as schema])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(defn- with-tenant-file [run]
  (let [directory (.toFile (Files/createTempDirectory "credric-turso-" (make-array FileAttribute 0)))]
    (try
      (run (io/file directory "tenant.db"))
      (finally
        (doseq [file (reverse (file-seq directory))]
          (io/delete-file file))))))

(def ^:private schema-image
  (delay
    (with-tenant-file
      (fn [file]
        (schema/create-database! {:database-file file})
        (Files/readAllBytes (.toPath file))))))

(defn with-tenant-db
  "Give a test its own real TursoDB copied from the initial schema."
  [{:keys [run]}]
  (with-tenant-file
    (fn [file]
      (with-open [output (io/output-stream file)]
        (.write output ^bytes @schema-image))
      (turso/with-connection {:database-file file :run run}))))
