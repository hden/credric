(ns credric.migrations
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [honey.sql :as sql])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)
   (java.util HexFormat)))

(def ^:private ledger
  "CREATE TABLE IF NOT EXISTS schema_migration (
     position INTEGER PRIMARY KEY,
     id TEXT NOT NULL UNIQUE,
     checksum TEXT NOT NULL
   )")

(defn- read-resource [path]
  (if-let [resource (io/resource path)]
    (slurp resource :encoding "UTF-8")
    (throw (ex-info "Migration resource not found" {:resource path}))))

(defn bundled-migrations
  "Read the ordered migration manifest and its SQL resources."
  []
  (mapv (fn [{:keys [id resource]}]
          {:id id :sql (read-resource resource)})
        (edn/read-string (read-resource "migrations.edn"))))

(defn- prepare [{:keys [id sql]}]
  (let [sql (str/replace sql "\r\n" "\n")
        bytes (.getBytes ^String sql StandardCharsets/UTF_8)
        checksum (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") bytes))
        statements (into [] (comp (map str/trim) (remove str/blank?))
                         (str/split sql #"(?m)^--;;[ \t]*$"))]
    (when (or (str/blank? id) (empty? statements))
      (throw (ex-info "A migration needs an ID and SQL" {:id id})))
    {:id id :checksum checksum :statements statements}))

(defn migrate!
  "Migrate one tenant DB. with-write-transaction must serialize schema writers
  before reading the ledger and commit or roll back the callback on one connection.
  The callback receives execute! and query! functions accepting SQL vectors."
  ([database] (migrate! database (bundled-migrations)))
  ([{:keys [with-write-transaction]} migrations]
   (let [prepared (mapv prepare migrations)
         expected (mapv #(select-keys % [:id :checksum]) prepared)]
     (when-not (= (count prepared) (count (into #{} (map :id) prepared)))
       (throw (ex-info "Migration IDs must be unique" {})))
     (with-write-transaction
       (fn [{:keys [execute! query!]}]
         (execute! [ledger])
         (let [applied (query! (sql/format {:select [:id :checksum]
                                            :from [:schema_migration]
                                            :order-by [:position]}
                                 {:quoted true}))
               applied-count (count applied)]
           (when-not (= applied (vec (take applied-count expected)))
             (throw (ex-info "Migration history differs from the bundled manifest"
                             {:type ::history-mismatch
                              :applied (mapv :id applied) :expected (mapv :id expected)})))
           (mapv (fn [position {:keys [id checksum statements]}]
                   (doseq [statement statements]
                     (execute! [statement]))
                   (execute! (sql/format {:insert-into :schema_migration
                                          :columns [:position :id :checksum]
                                          :values [[position id checksum]]}
                                         {:quoted true}))
                   id)
                 (iterate inc (inc applied-count))
                 (subvec prepared applied-count))))))))
