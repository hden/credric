CREATE TABLE "transaction" (
    id TEXT PRIMARY KEY NOT NULL,
    created_at TEXT NOT NULL,
    actor_ref TEXT NOT NULL,
    client_ref TEXT NOT NULL DEFAULT '',
    idempotency_key TEXT,
    intent_json TEXT CHECK (intent_json IS NULL OR json_valid(intent_json)),
    changed INTEGER NOT NULL CHECK (changed IN (0, 1)),
    result_relationship_property_id TEXT REFERENCES relationship_property (id),
    CHECK ((idempotency_key IS NULL) = (intent_json IS NULL)),
    UNIQUE (actor_ref, client_ref, idempotency_key)
);
--;;

CREATE TABLE authorization_model (
    id TEXT PRIMARY KEY NOT NULL,
    created_at TEXT NOT NULL,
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
    created_at TEXT NOT NULL,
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
    guarded_by_property_id TEXT NOT NULL,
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

CREATE TABLE metadata_target (
    target_kind TEXT NOT NULL CHECK (target_kind IN ('tenant', 'resource', 'principal')),
    target_ref TEXT NOT NULL,
    current_property_id TEXT,
    CHECK ((target_kind = 'tenant') = (target_ref = '')),
    PRIMARY KEY (target_kind, target_ref),
    FOREIGN KEY (target_kind, target_ref, current_property_id)
        REFERENCES metadata_target_property (target_kind, target_ref, id)
);
--;;

CREATE TABLE metadata_target_property (
    id TEXT PRIMARY KEY NOT NULL,
    target_kind TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    metadata_json TEXT NOT NULL CHECK (json_valid(metadata_json)),
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES "transaction" (id),
    UNIQUE (target_kind, target_ref, id),
    FOREIGN KEY (target_kind, target_ref) REFERENCES metadata_target (target_kind, target_ref)
);
