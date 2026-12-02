ALTER TABLE "transaction" ADD COLUMN legacy_audit_json TEXT;
--;;

UPDATE "transaction" AS t SET legacy_audit_json = json_object(
    'model_activations', json((
        SELECT json_group_array(json_object(
            'id', a.id, 'model_id', a.authorization_model_id,
            'property_id', a.authorization_model_property_id, 'created_at', a.created_at, 'order', a.generation
        ))
        FROM authorization_model_activation a WHERE a.created_by_transaction_id = t.id
    ))
)
WHERE EXISTS (SELECT 1 FROM authorization_model_activation a WHERE a.created_by_transaction_id = t.id);
--;;

DROP TABLE authorization_model_activation;
--;;

DROP INDEX relationship_current_by_target;
--;;

DROP INDEX relationship_current_by_subject;
--;;

ALTER TABLE relationship_property RENAME TO old_relationship_property;
--;;

ALTER TABLE relationship_tombstone RENAME TO old_relationship_tombstone;
--;;

ALTER TABLE relationship RENAME TO old_relationship;
--;;

ALTER TABLE authorization_model_property RENAME TO old_authorization_model_property;
--;;

ALTER TABLE authorization_model_tombstone RENAME TO old_authorization_model_tombstone;
--;;

ALTER TABLE authorization_model RENAME TO old_authorization_model;
--;;

CREATE TABLE authorization_model (
    id TEXT PRIMARY KEY NOT NULL,
    created_at TEXT,
    current_property_id TEXT,
    FOREIGN KEY (id, current_property_id)
        REFERENCES authorization_model_property (authorization_model_id, id)
);
--;;

CREATE TABLE authorization_model_property (
    id TEXT PRIMARY KEY NOT NULL,
    authorization_model_id TEXT NOT NULL REFERENCES authorization_model (id),
    definition_json TEXT NOT NULL,
    metadata_json TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(metadata_json)),
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES "transaction" (id),
    UNIQUE (authorization_model_id, id)
);
--;;

CREATE TABLE authorization_model_tombstone (
    id TEXT PRIMARY KEY NOT NULL,
    authorization_model_id TEXT NOT NULL REFERENCES authorization_model (id),
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES "transaction" (id)
);
--;;

CREATE TABLE relationship (
    id TEXT PRIMARY KEY NOT NULL,
    authorization_model_id TEXT NOT NULL REFERENCES authorization_model (id),
    target_kind_key TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    relation_key TEXT NOT NULL,
    subject_kind_key TEXT NOT NULL,
    subject_ref TEXT NOT NULL,
    subject_relation_key TEXT NOT NULL DEFAULT '',
    created_at TEXT,
    current_property_id TEXT,
    UNIQUE (authorization_model_id, target_kind_key, target_ref, relation_key,
            subject_kind_key, subject_ref, subject_relation_key),
    UNIQUE (id, authorization_model_id),
    FOREIGN KEY (id, current_property_id) REFERENCES relationship_property (relationship_id, id)
);
--;;

CREATE TABLE relationship_property (
    id TEXT PRIMARY KEY NOT NULL,
    relationship_id TEXT NOT NULL,
    authorization_model_id TEXT NOT NULL,
    guarded_by_property_id TEXT,
    metadata_json TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(metadata_json)),
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES "transaction" (id),
    UNIQUE (relationship_id, id),
    FOREIGN KEY (relationship_id, authorization_model_id)
        REFERENCES relationship (id, authorization_model_id),
    FOREIGN KEY (authorization_model_id, guarded_by_property_id)
        REFERENCES authorization_model_property (authorization_model_id, id)
);
--;;

CREATE TABLE relationship_tombstone (
    id TEXT PRIMARY KEY NOT NULL,
    relationship_id TEXT NOT NULL REFERENCES relationship (id),
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES "transaction" (id)
);
--;;

INSERT INTO authorization_model (id, created_at)
SELECT id, created_at FROM old_authorization_model;
--;;

INSERT INTO authorization_model_property
    (id, authorization_model_id, definition_json, created_at, created_by_transaction_id)
SELECT id, authorization_model_id, definition_json, created_at, created_by_transaction_id
FROM old_authorization_model_property;
--;;

INSERT INTO authorization_model_tombstone
SELECT id, authorization_model_id, created_at, created_by_transaction_id
FROM old_authorization_model_tombstone;
--;;

UPDATE authorization_model AS a SET current_property_id = (
    SELECT current_property_id FROM old_authorization_model o WHERE o.id = a.id
);
--;;

INSERT INTO relationship (id, authorization_model_id, target_kind_key, target_ref, relation_key,
    subject_kind_key, subject_ref, subject_relation_key, created_at)
SELECT id, authorization_model_id, target_type_id, target_ref, relation_id,
       subject_type_id, subject_ref, subject_relation_id, created_at
FROM old_relationship;
--;;

INSERT INTO relationship_property
    (id, relationship_id, authorization_model_id, created_at, created_by_transaction_id)
SELECT p.id, p.relationship_id, r.authorization_model_id, p.created_at, p.created_by_transaction_id
FROM old_relationship_property p JOIN old_relationship r ON r.id = p.relationship_id;
--;;

INSERT INTO relationship_tombstone
SELECT id, relationship_id, created_at, created_by_transaction_id FROM old_relationship_tombstone;
--;;

UPDATE relationship AS r SET current_property_id = (
    SELECT current_property_id FROM old_relationship o WHERE o.id = r.id
);
--;;

CREATE INDEX relationship_current_by_target ON relationship
    (authorization_model_id, target_kind_key, target_ref, relation_key)
    WHERE current_property_id IS NOT NULL;
--;;

CREATE INDEX relationship_current_by_subject ON relationship
    (authorization_model_id, subject_kind_key, subject_ref, subject_relation_key)
    WHERE current_property_id IS NOT NULL;
--;;

CREATE INDEX relationship_property_history ON relationship_property (relationship_id, created_at, id);
--;;

CREATE INDEX relationship_tombstone_history ON relationship_tombstone (relationship_id, created_at, id);
--;;

ALTER TABLE "transaction" ADD COLUMN result_relationship_property_id TEXT REFERENCES relationship_property (id);
--;;

CREATE VIEW old_relationship_intent AS
SELECT t.id, r.id AS relationship_id, t.generation AS result_generation,
       json_extract(t.intent_json, '$[2]') AS expected_generation
FROM (
    SELECT id, generation, CASE WHEN json_valid(intent_json) THEN intent_json END AS intent_json
    FROM "transaction" WHERE idempotency_key IS NOT NULL
) t
JOIN old_relationship r
  ON r.target_type_id = json_extract(t.intent_json, '$[1].target_type_id')
 AND r.target_ref = json_extract(t.intent_json, '$[1].target_ref')
 AND r.relation_id = json_extract(t.intent_json, '$[1].relation_id')
 AND r.subject_type_id = json_extract(t.intent_json, '$[1].subject_type_id')
 AND r.subject_ref = json_extract(t.intent_json, '$[1].subject_ref')
 AND r.subject_relation_id = json_extract(t.intent_json, '$[1].subject_relation_id')
GROUP BY t.id HAVING count(*) = 1;
--;;

UPDATE "transaction" AS t SET result_relationship_property_id = COALESCE(
    (SELECT p.id FROM old_relationship_property p WHERE p.created_by_transaction_id = t.id
     AND t.changed = 1 AND p.revision = t.generation LIMIT 1),
    (SELECT p.id FROM old_relationship_intent i JOIN old_relationship_property p
        ON p.relationship_id = i.relationship_id AND p.revision = i.result_generation
     WHERE i.id = t.id)
)
WHERE t.idempotency_key IS NOT NULL;
--;;

UPDATE "transaction" AS t
SET intent_json = json_set(intent_json, '$[2]', json_array('if-current', (
    SELECT p.id FROM old_relationship_intent i JOIN old_relationship_property p
        ON p.relationship_id = i.relationship_id AND p.revision = i.expected_generation
    WHERE i.id = t.id
)))
WHERE json_type(CASE WHEN json_valid(intent_json) THEN intent_json END, '$[2]') = 'integer'
  AND (json_extract(intent_json, '$[2]') = 0
       OR EXISTS (
           SELECT 1 FROM old_relationship_intent i
           WHERE i.id = t.id AND (
               EXISTS (SELECT 1 FROM old_relationship_property p
                       WHERE p.relationship_id = i.relationship_id AND p.revision = i.expected_generation)
               OR EXISTS (SELECT 1 FROM old_relationship_tombstone p
                          WHERE p.relationship_id = i.relationship_id AND p.revision = i.expected_generation)
           )
       ));
--;;

UPDATE "transaction" SET legacy_audit_json = json_set(
    COALESCE(legacy_audit_json, '{}'), '$.relationship_result_generation', generation
)
WHERE idempotency_key IS NOT NULL AND generation > 0 AND result_relationship_property_id IS NULL;
--;;

DROP VIEW old_relationship_intent;
--;;

ALTER TABLE "transaction" DROP COLUMN generation;
--;;

UPDATE old_relationship SET current_property_id = NULL;
--;;

UPDATE old_authorization_model SET current_property_id = NULL;
--;;

DROP TABLE old_relationship_property;
--;;

DROP TABLE old_relationship_tombstone;
--;;

DROP TABLE old_relationship;
--;;

DROP TABLE old_authorization_model_property;
--;;

DROP TABLE old_authorization_model_tombstone;
--;;

DROP TABLE old_authorization_model;
