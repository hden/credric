ALTER TABLE tenant RENAME TO legacy_tenant;
--;;

ALTER TABLE idempotency_receipt RENAME TO legacy_idempotency_receipt;
--;;

ALTER TABLE operation_transaction RENAME TO legacy_operation_transaction;
--;;

ALTER TABLE authorization_model RENAME TO legacy_authorization_model;
--;;

ALTER TABLE model_revision RENAME TO legacy_model_revision;
--;;

ALTER TABLE model_activation RENAME TO legacy_model_activation;
--;;

ALTER TABLE relationship RENAME TO legacy_relationship;
--;;

ALTER TABLE relationship_version RENAME TO legacy_relationship_version;
--;;

ALTER TABLE metadata_entry RENAME TO legacy_metadata_entry;
--;;

ALTER TABLE metadata_version RENAME TO legacy_metadata_version;
--;;

CREATE TABLE tenant (
    id TEXT PRIMARY KEY NOT NULL,
    singleton INTEGER NOT NULL UNIQUE DEFAULT 1 CHECK (singleton = 1)
);
--;;

CREATE TABLE write_transaction (
    id TEXT PRIMARY KEY NOT NULL,
    created_at TEXT,
    actor_ref TEXT NOT NULL,
    client_ref TEXT NOT NULL DEFAULT '',
    request_id TEXT,
    idempotency_key TEXT,
    intent_json TEXT,
    changed INTEGER NOT NULL CHECK (changed IN (0, 1)),
    generation INTEGER,
    CHECK ((idempotency_key IS NULL) = (intent_json IS NULL)),
    UNIQUE (actor_ref, client_ref, idempotency_key)
);
--;;

CREATE TABLE data_model (
    id TEXT PRIMARY KEY NOT NULL,
    created_at TEXT,
    generation INTEGER NOT NULL DEFAULT 0,
    current_property_id TEXT,
    FOREIGN KEY (id, current_property_id) REFERENCES data_model_property (data_model_id, id)
);
--;;

CREATE TABLE data_model_property (
    id TEXT PRIMARY KEY NOT NULL,
    data_model_id TEXT NOT NULL REFERENCES data_model (id),
    revision INTEGER NOT NULL,
    definition_json TEXT NOT NULL,
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES write_transaction (id),
    UNIQUE (data_model_id, id),
    UNIQUE (data_model_id, revision)
);
--;;

CREATE TABLE relationship (
    id TEXT PRIMARY KEY NOT NULL,
    created_at TEXT,
    generation INTEGER NOT NULL DEFAULT 0,
    current_property_id TEXT,
    data_model_id TEXT NOT NULL REFERENCES data_model (id),
    target_type TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    relation_name TEXT NOT NULL,
    subject_type TEXT NOT NULL,
    subject_ref TEXT NOT NULL,
    subject_relation_name TEXT NOT NULL DEFAULT '',
    UNIQUE (data_model_id, target_type, target_ref, relation_name,
            subject_type, subject_ref, subject_relation_name),
    FOREIGN KEY (id, current_property_id, generation)
        REFERENCES relationship_property (relationship_id, id, revision)
);
--;;

CREATE TABLE relationship_property (
    id TEXT PRIMARY KEY NOT NULL,
    relationship_id TEXT NOT NULL REFERENCES relationship (id),
    revision INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES write_transaction (id),
    UNIQUE (relationship_id, id, revision),
    UNIQUE (relationship_id, revision)
);
--;;

CREATE TABLE relationship_tombstone (
    id TEXT PRIMARY KEY NOT NULL,
    relationship_id TEXT NOT NULL REFERENCES relationship (id),
    revision INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES write_transaction (id),
    UNIQUE (relationship_id, revision)
);
--;;

CREATE TABLE metadata (
    id TEXT PRIMARY KEY NOT NULL,
    created_at TEXT,
    generation INTEGER NOT NULL DEFAULT 0,
    current_property_id TEXT,
    target_kind TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    scope TEXT NOT NULL CHECK (scope IN ('system', 'user', 'app')),
    owner_ref TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('label', 'attribute')),
    name TEXT NOT NULL,
    CHECK (scope <> 'system' OR owner_ref = 'system'),
    UNIQUE (target_kind, target_ref, scope, owner_ref, kind, name),
    FOREIGN KEY (id, current_property_id, generation)
        REFERENCES metadata_property (metadata_id, id, revision)
);
--;;

CREATE TABLE metadata_property (
    id TEXT PRIMARY KEY NOT NULL,
    metadata_id TEXT NOT NULL REFERENCES metadata (id),
    revision INTEGER NOT NULL,
    value_json TEXT NOT NULL,
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES write_transaction (id),
    UNIQUE (metadata_id, id, revision),
    UNIQUE (metadata_id, revision)
);
--;;

CREATE TABLE metadata_tombstone (
    id TEXT PRIMARY KEY NOT NULL,
    metadata_id TEXT NOT NULL REFERENCES metadata (id),
    revision INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES write_transaction (id),
    UNIQUE (metadata_id, revision)
);
--;;

CREATE TABLE data_model_tombstone (
    id TEXT PRIMARY KEY NOT NULL,
    data_model_id TEXT NOT NULL REFERENCES data_model (id),
    revision INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES write_transaction (id),
    UNIQUE (data_model_id, revision)
);
--;;

CREATE TABLE data_model_activation (
    id TEXT PRIMARY KEY NOT NULL,
    data_model_id TEXT NOT NULL REFERENCES data_model (id),
    data_model_property_id TEXT NOT NULL,
    generation INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES write_transaction (id),
    UNIQUE (data_model_id, generation),
    FOREIGN KEY (data_model_id, data_model_property_id) REFERENCES data_model_property (data_model_id, id)
);
--;;

CREATE INDEX relationship_current_by_target ON relationship (data_model_id, target_type, target_ref, relation_name)
    WHERE current_property_id IS NOT NULL;
--;;

CREATE INDEX relationship_current_by_subject ON relationship (data_model_id, subject_type, subject_ref, subject_relation_name)
    WHERE current_property_id IS NOT NULL;
--;;

CREATE INDEX metadata_current_by_label ON metadata (target_kind, scope, owner_ref, name)
    WHERE current_property_id IS NOT NULL AND kind = 'label';
--;;

INSERT INTO tenant (id, singleton) SELECT tenant_id, singleton FROM legacy_tenant;
--;;

INSERT INTO write_transaction (id, created_at, actor_ref, client_ref, request_id, idempotency_key, intent_json, changed, generation)
SELECT t.transaction_id, t.recorded_at, t.actor_ref, coalesce(t.client_ref, ''), t.request_id,
       r.idempotency_key, r.intent_json, 1,
       CASE WHEN json_valid(r.outcome_json) THEN json_extract(r.outcome_json, '$.generation') END
FROM legacy_operation_transaction t
LEFT JOIN legacy_idempotency_receipt r ON t.transaction_id = r.transaction_id;
--;;

-- Historical rows without IDs use a deterministic epoch-zero ULID range.
-- Their real timestamps, where available, are stored independently.
INSERT INTO write_transaction (id, actor_ref, client_ref, idempotency_key, intent_json, changed, generation)
SELECT '0000000000' || printf('1%015X', row_number() OVER (ORDER BY actor_ref, client_ref, idempotency_key)),
       actor_ref, client_ref, idempotency_key, intent_json, 0,
       CASE WHEN json_valid(outcome_json) THEN json_extract(outcome_json, '$.generation') END
FROM legacy_idempotency_receipt WHERE transaction_id IS NULL;
--;;

INSERT INTO data_model (id, generation, created_at)
SELECT a.model_id, a.generation,
       (SELECT min(t.created_at) FROM legacy_model_revision v JOIN write_transaction t ON t.id = v.transaction_id
        WHERE v.model_id = a.model_id)
FROM legacy_authorization_model a;
--;;

INSERT INTO relationship (id, generation, data_model_id, target_type, target_ref, relation_name,
                          subject_type, subject_ref, subject_relation_name, created_at)
SELECT r.relationship_id, r.generation, r.model_id, r.target_type, r.target_ref, r.relation_name,
       r.subject_type, r.subject_ref, r.subject_relation,
       (SELECT min(t.created_at) FROM legacy_relationship_version v JOIN write_transaction t ON t.id = v.transaction_id
        WHERE v.relationship_id = r.relationship_id)
FROM legacy_relationship r;
--;;

INSERT INTO metadata (id, generation, target_kind, target_ref, scope, owner_ref, kind, name, created_at)
SELECT m.entry_id, m.generation, m.target_kind, m.target_key, m.scope, m.owner_key, m.entry_kind, m.key_name,
       (SELECT min(t.created_at) FROM legacy_metadata_version v JOIN write_transaction t ON t.id = v.transaction_id
        WHERE v.entry_id = m.entry_id)
FROM legacy_metadata_entry m;
--;;

INSERT INTO data_model_property (id, data_model_id, revision, definition_json, created_at, created_by_transaction_id)
SELECT '0000000000' || printf('2%015X', row_number() OVER (ORDER BY v.model_id, v.revision)),
       v.model_id, v.revision, v.definition_json, t.created_at, t.id
FROM legacy_model_revision v JOIN write_transaction t ON t.id = v.transaction_id;
--;;

INSERT INTO data_model_activation (id, data_model_id, data_model_property_id, generation, created_at, created_by_transaction_id)
SELECT '0000000000' || printf('3%015X', row_number() OVER (ORDER BY a.model_id, a.generation)),
       a.model_id, p.id, a.generation, t.created_at, t.id
FROM legacy_model_activation a
JOIN data_model_property p ON p.data_model_id = a.model_id AND p.revision = a.revision
JOIN write_transaction t ON t.id = a.transaction_id;
--;;

UPDATE data_model SET current_property_id = (
    SELECT p.id FROM legacy_authorization_model o JOIN data_model_property p
    ON p.data_model_id = o.model_id AND p.revision = o.active_revision
    WHERE o.model_id = data_model.id
);
--;;

INSERT INTO relationship_property (id, relationship_id, revision, created_at, created_by_transaction_id)
SELECT '0000000000' || printf('4%015X', row_number() OVER (ORDER BY v.relationship_id, v.generation)),
       v.relationship_id, v.generation, t.created_at, t.id
FROM legacy_relationship_version v JOIN write_transaction t ON t.id = v.transaction_id
WHERE v.kind = 'attributes';
--;;

INSERT INTO relationship_tombstone (id, relationship_id, revision, created_at, created_by_transaction_id)
SELECT '0000000000' || printf('5%015X', row_number() OVER (ORDER BY v.relationship_id, v.generation)),
       v.relationship_id, v.generation, t.created_at, t.id
FROM legacy_relationship_version v JOIN write_transaction t ON t.id = v.transaction_id
WHERE v.kind = 'tombstone';
--;;

UPDATE relationship SET current_property_id = (
    SELECT p.id FROM legacy_relationship o JOIN relationship_property p
    ON p.relationship_id = o.relationship_id AND p.revision = o.current_generation
    WHERE o.relationship_id = relationship.id
);
--;;

INSERT INTO metadata_property (id, metadata_id, revision, created_at, created_by_transaction_id, value_json)
SELECT '0000000000' || printf('6%015X', row_number() OVER (ORDER BY v.entry_id, v.generation)),
       v.entry_id, v.generation, t.created_at, t.id, v.value_json
FROM legacy_metadata_version v JOIN write_transaction t ON t.id = v.transaction_id
WHERE v.kind = 'attributes';
--;;

INSERT INTO metadata_tombstone (id, metadata_id, revision, created_at, created_by_transaction_id)
SELECT '0000000000' || printf('7%015X', row_number() OVER (ORDER BY v.entry_id, v.generation)),
       v.entry_id, v.generation, t.created_at, t.id
FROM legacy_metadata_version v JOIN write_transaction t ON t.id = v.transaction_id
WHERE v.kind = 'tombstone';
--;;

UPDATE metadata SET current_property_id = (
    SELECT p.id FROM legacy_metadata_entry o JOIN metadata_property p
    ON p.metadata_id = o.entry_id AND p.revision = o.current_generation
    WHERE o.entry_id = metadata.id
);
--;;

UPDATE legacy_authorization_model SET active_revision = NULL;
--;;

UPDATE legacy_relationship SET current_generation = NULL;
--;;

UPDATE legacy_metadata_entry SET current_generation = NULL;
--;;

DROP TABLE legacy_idempotency_receipt;
--;;

DROP TABLE legacy_metadata_version;
--;;

DROP TABLE legacy_metadata_entry;
--;;

DROP TABLE legacy_relationship_version;
--;;

DROP TABLE legacy_relationship;
--;;

DROP TABLE legacy_model_activation;
--;;

DROP TABLE legacy_model_revision;
--;;

DROP TABLE legacy_authorization_model;
--;;

DROP TABLE legacy_operation_transaction;
--;;

DROP TABLE legacy_tenant;
