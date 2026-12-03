(ns credric.domain)

(defn anomaly [category code message]
  {:cognitect.anomalies/category (keyword "cognitect.anomalies" (name category))
   :credric.error/code (keyword "credric.error" (name code))
   :cognitect.anomalies/message message})

(defn qualified-id [value]
  (when-let [text (cond
                    (qualified-keyword? value) (subs (str value) 1)
                    (string? value) value)]
    (when (re-matches #"[a-zA-Z0-9][a-zA-Z0-9._-]*/[a-zA-Z0-9][a-zA-Z0-9._-]*" text)
      (keyword text))))

(defn parse-ref [valid-id? input]
  (when-let [type (qualified-id (:type input))]
    (when (and (valid-id? (:authority input))
               (valid-id? (:id input)))
      {:type type :authority (:authority input) :id (:id input)})))

(defn parse-relationship [valid-id? input]
  (let [target (parse-ref valid-id? (:target input))
        subject (parse-ref valid-id? (:subject input))
        relation (qualified-id (:relation input))
        raw-subject-relation (:subject-relation input)
        subject-relation (qualified-id raw-subject-relation)]
    (when (and target subject relation
               (or (nil? raw-subject-relation) subject-relation))
      {:target target :relation relation
       :subject subject :subject-relation subject-relation})))

(defn parse-check [valid-id? input]
  (let [principal (parse-ref valid-id? (:principal input))
        resource (parse-ref valid-id? (:resource input))
        permission (qualified-id (:permission input))]
    (if (and principal resource permission)
      {:principal principal :resource resource :permission permission}
      (anomaly :incorrect :invalid-check
               "A principal, resource and qualified permission are required."))))
