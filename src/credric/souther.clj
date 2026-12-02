(ns credric.souther
  (:require
   [credric.policy :as policy])
  (:import
   (credric.model.authorization AdmitSubject DirectType SubjectAdmitted SubjectSetType)
   (credric.model.identity Identifier)))

(def ^:private admission (AdmitSubject/of))

(defn valid-identifier? [value]
  (and (string? value)
       (let [code-points (.toArray (.codePoints ^String value))]
         (.isOk (.decode (Identifier/decoder) (vec code-points))))))

(defn- qualified-text [value]
  (when (qualified-keyword? value)
    (str (namespace value) "/" (name value))))

(defn- subject-type [[type-name relation]]
  (if relation
    (.getOrThrow (.decode (SubjectSetType/decoder)
                   {"typeName" (qualified-text type-name)
                    "relation" (qualified-text relation)}))
    (.getOrThrow (.decode (DirectType/decoder)
                   {"typeName" (qualified-text type-name)}))))

(defn admits-relationship?
  "Evaluate the subject constraint declared on the target relation."
  [model {:keys [subject subject-relation] :as relationship}]
  (let [declared (mapv subject-type (policy/declared-subject-types model relationship))
        candidate (subject-type [(:type subject) subject-relation])]
    (instance? SubjectAdmitted (.apply ^AdmitSubject admission declared candidate))))
