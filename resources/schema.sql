-- Proposed schema for one tenant database. The memory adapter does not use it.
PRAGMA foreign_keys = ON;

CREATE TABLE tenant (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    tenant_id TEXT NOT NULL UNIQUE
);

CREATE TABLE operation_transaction (
    transaction_id TEXT PRIMARY KEY NOT NULL,
    actor_ref TEXT NOT NULL,
    client_ref TEXT,
    recorded_at TEXT NOT NULL,
    request_id TEXT
);

CREATE TABLE authorization_model (
    model_id TEXT PRIMARY KEY NOT NULL,
    active_revision INTEGER,
    generation INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY (model_id, active_revision)
        REFERENCES model_revision (model_id, revision)
);

CREATE TABLE model_revision (
    model_id TEXT NOT NULL REFERENCES authorization_model (model_id),
    revision INTEGER NOT NULL,
    definition_json TEXT NOT NULL,
    transaction_id TEXT NOT NULL REFERENCES operation_transaction (transaction_id),
    PRIMARY KEY (model_id, revision)
);

CREATE TABLE model_activation (
    model_id TEXT NOT NULL REFERENCES authorization_model (model_id),
    generation INTEGER NOT NULL,
    revision INTEGER NOT NULL,
    transaction_id TEXT NOT NULL REFERENCES operation_transaction (transaction_id),
    PRIMARY KEY (model_id, generation),
    FOREIGN KEY (model_id, revision) REFERENCES model_revision (model_id, revision)
);

CREATE TABLE relationship (
    relationship_id TEXT PRIMARY KEY NOT NULL,
    model_id TEXT NOT NULL REFERENCES authorization_model (model_id),
    target_type TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    relation_name TEXT NOT NULL,
    subject_type TEXT NOT NULL,
    subject_ref TEXT NOT NULL,
    subject_relation TEXT NOT NULL DEFAULT '',
    generation INTEGER NOT NULL DEFAULT 0,
    current_generation INTEGER CHECK (current_generation = generation),
    UNIQUE (model_id, target_type, target_ref, relation_name,
            subject_type, subject_ref, subject_relation),
    FOREIGN KEY (relationship_id, current_generation)
        REFERENCES relationship_version (relationship_id, generation)
);

CREATE TABLE relationship_version (
    relationship_id TEXT NOT NULL REFERENCES relationship (relationship_id),
    generation INTEGER NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('attributes', 'tombstone')),
    transaction_id TEXT NOT NULL REFERENCES operation_transaction (transaction_id),
    PRIMARY KEY (relationship_id, generation)
);

CREATE INDEX relationship_active_by_target
    ON relationship (model_id, target_type, target_ref, relation_name)
    WHERE current_generation IS NOT NULL;

CREATE INDEX relationship_active_by_subject
    ON relationship (model_id, subject_type, subject_ref, subject_relation)
    WHERE current_generation IS NOT NULL;

CREATE TABLE metadata_entry (
    entry_id TEXT PRIMARY KEY NOT NULL,
    target_kind TEXT NOT NULL,
    target_key TEXT NOT NULL,
    scope TEXT NOT NULL CHECK (scope IN ('system', 'user', 'app')),
    owner_key TEXT NOT NULL,
    entry_kind TEXT NOT NULL CHECK (entry_kind IN ('label', 'attribute')),
    key_name TEXT NOT NULL,
    generation INTEGER NOT NULL DEFAULT 0,
    current_generation INTEGER CHECK (current_generation = generation),
    CHECK (scope <> 'system' OR owner_key = 'system'),
    UNIQUE (target_kind, target_key, scope, owner_key, entry_kind, key_name),
    FOREIGN KEY (entry_id, current_generation)
        REFERENCES metadata_version (entry_id, generation)
);

CREATE TABLE metadata_version (
    entry_id TEXT NOT NULL REFERENCES metadata_entry (entry_id),
    generation INTEGER NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('attributes', 'tombstone')),
    value_json TEXT,
    transaction_id TEXT NOT NULL REFERENCES operation_transaction (transaction_id),
    CHECK ((kind = 'attributes' AND value_json IS NOT NULL)
        OR (kind = 'tombstone' AND value_json IS NULL)),
    PRIMARY KEY (entry_id, generation)
);

CREATE INDEX metadata_label_keys
    ON metadata_entry (target_kind, scope, owner_key, key_name)
    WHERE entry_kind = 'label' AND current_generation IS NOT NULL;

CREATE TABLE idempotency_receipt (
    actor_ref TEXT NOT NULL,
    client_ref TEXT NOT NULL DEFAULT '',
    idempotency_key TEXT NOT NULL,
    intent_json TEXT NOT NULL,
    outcome_json TEXT NOT NULL,
    transaction_id TEXT REFERENCES operation_transaction (transaction_id),
    expires_at TEXT NOT NULL,
    PRIMARY KEY (actor_ref, client_ref, idempotency_key)
);

CREATE INDEX idempotency_receipt_expiry ON idempotency_receipt (expires_at);
