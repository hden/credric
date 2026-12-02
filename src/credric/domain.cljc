(ns credric.domain
  (:require [clojure.string :as str]))

(defn anomaly [category code message]
  {:cognitect.anomalies/category (keyword "cognitect.anomalies" (name category))
   :credric.error/code (keyword "credric.error" (name code))
   :cognitect.anomalies/message message})

(defn qualified-name [value]
  (when-let [text (cond
                    (qualified-keyword? value) (subs (str value) 1)
                    (string? value) value)]
    (when (re-matches #"[a-zA-Z0-9][a-zA-Z0-9._-]*/[a-zA-Z0-9][a-zA-Z0-9._-]*" text)
      (keyword text))))

(defn- nonblank-string? [value]
  (and (string? value) (not (str/blank? value))))

(defn parse-ref [input]
  (when-let [type (qualified-name (:type input))]
    (when (and (nonblank-string? (:authority input))
               (nonblank-string? (:id input)))
      {:type type :authority (:authority input) :id (:id input)})))

(defn parse-relationship [input]
  (let [target (parse-ref (:target input))
        subject (parse-ref (:subject input))
        relation (qualified-name (:relation input))
        raw-subject-relation (:subject-relation input)
        subject-relation (qualified-name raw-subject-relation)]
    (when (and target subject relation
               (or (nil? raw-subject-relation) subject-relation))
      {:target target :relation relation
       :subject subject :subject-relation subject-relation})))

(defn parse-write
  "Build a command from a trusted caller context and request data."
  [context input]
  (let [actor (parse-ref (:actor context))
        raw-client (:client context)
        client (parse-ref raw-client)
        tuple (parse-relationship (:relationship input))
        idempotency-key (:idempotency-key input)
        expected-generation (:expected-generation input)]
    (if (and actor (or (nil? raw-client) client) tuple
             (nonblank-string? idempotency-key)
             (contains? #{:put :delete} (:operation input))
             (or (nil? expected-generation)
                 (and (integer? expected-generation)
                      (<= 0 expected-generation 9007199254740991))))
      {:actor actor :client client :idempotency-key idempotency-key
       :operation (:operation input) :relationship tuple
       :expected-generation expected-generation}
      (anomaly :incorrect :invalid-write
               "A relationship, operation, caller and idempotency key are required."))))

(defn parse-check [input]
  (let [principal (parse-ref (:principal input))
        resource (parse-ref (:resource input))
        permission (qualified-name (:permission input))]
    (if (and principal resource permission)
      {:principal principal :resource resource :permission permission}
      (anomaly :incorrect :invalid-check
               "A principal, resource and qualified permission are required."))))
