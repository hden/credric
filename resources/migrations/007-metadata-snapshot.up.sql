ALTER TABLE tenant RENAME TO old_tenant;
--;;

CREATE TABLE tenant (
    id TEXT PRIMARY KEY NOT NULL,
    singleton INTEGER NOT NULL UNIQUE DEFAULT 1 CHECK (singleton = 1),
    current_property_id TEXT,
    FOREIGN KEY (id, current_property_id) REFERENCES tenant_property (tenant_id, id)
);
--;;

CREATE TABLE tenant_property (
    id TEXT PRIMARY KEY NOT NULL,
    tenant_id TEXT NOT NULL REFERENCES tenant (id),
    metadata_json TEXT NOT NULL CHECK (json_valid(metadata_json)),
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES "transaction" (id),
    UNIQUE (tenant_id, id)
);
--;;

INSERT INTO tenant (id, singleton) SELECT id, singleton FROM old_tenant;
--;;

DROP TABLE old_tenant;
--;;

CREATE TABLE external_annotation (
    target_kind TEXT NOT NULL CHECK (target_kind IN ('resource', 'principal')),
    target_ref TEXT NOT NULL,
    current_property_id TEXT,
    PRIMARY KEY (target_kind, target_ref),
    FOREIGN KEY (target_kind, target_ref, current_property_id)
        REFERENCES external_annotation_property (target_kind, target_ref, id)
);
--;;

CREATE TABLE external_annotation_property (
    id TEXT PRIMARY KEY NOT NULL,
    target_kind TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    metadata_json TEXT NOT NULL CHECK (json_valid(metadata_json)),
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES "transaction" (id),
    UNIQUE (target_kind, target_ref, id),
    FOREIGN KEY (target_kind, target_ref) REFERENCES external_annotation (target_kind, target_ref)
);
--;;

-- Preserve the original key edits (including deletions and their attribution).
UPDATE "transaction" AS t SET legacy_audit_json = json_set(
    COALESCE(legacy_audit_json, '{}'), '$.annotations', json((
        SELECT json_group_array(json_object(
            'target_kind', p.target_kind, 'target_ref', p.target_ref, 'scope', p.scope,
            'owner_ref', p.owner_ref, 'kind', p.kind, 'key', p.key_id,
            'order', p.revision, 'value_json', p.value_json, 'created_at', p.created_at
        )) FROM target_property p WHERE p.created_by_transaction_id = t.id
    ))
)
WHERE EXISTS (SELECT 1 FROM target_property p WHERE p.created_by_transaction_id = t.id);
--;;

-- Use a synthetic import transaction so the reconstructed snapshots do not
-- claim to have been written by one of the historical callers.
CREATE TABLE annotation_import (
    id TEXT PRIMARY KEY NOT NULL,
    target_kind TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    metadata_json TEXT NOT NULL
);
--;;

INSERT INTO annotation_import
SELECT '0000000000' || printf('A%015X', row_number() OVER (ORDER BY target_kind, target_ref)),
       target_kind, target_ref,
       json_group_array(json_array('', scope, owner_ref, kind, key_id, json(value_json)))
FROM target_property_current
WHERE target_kind IN ('resource', 'principal')
   OR (target_kind = 'tenant' AND target_ref IN (SELECT id FROM tenant))
   OR (target_kind = 'relationship' AND target_ref IN (
       SELECT id FROM relationship WHERE current_property_id IS NOT NULL))
   OR (target_kind = 'authorization_model' AND target_ref IN (
       SELECT id FROM authorization_model WHERE current_property_id IS NOT NULL))
GROUP BY target_kind, target_ref;
--;;

INSERT INTO "transaction" (id, created_at, actor_ref, changed)
SELECT '0000000000B000000000000000', strftime('%Y-%m-%dT%H:%M:%fZ', 'now'),
       '["credric.system/service","credric","metadata-import"]', 1
WHERE EXISTS (SELECT 1 FROM annotation_import);
--;;

INSERT INTO tenant_property
SELECT a.id, a.target_ref, a.metadata_json, t.created_at, t.id
FROM annotation_import a JOIN "transaction" t ON t.id = '0000000000B000000000000000'
WHERE a.target_kind = 'tenant';
--;;

UPDATE tenant AS t SET current_property_id = (
    SELECT id FROM annotation_import a WHERE a.target_kind = 'tenant' AND a.target_ref = t.id
) WHERE EXISTS (SELECT 1 FROM annotation_import a WHERE a.target_kind = 'tenant' AND a.target_ref = t.id);
--;;

INSERT INTO relationship_property
    (id, relationship_id, authorization_model_id, guarded_by_property_id,
     metadata_json, created_at, created_by_transaction_id)
SELECT a.id, r.id, r.authorization_model_id, p.guarded_by_property_id,
       a.metadata_json, t.created_at, t.id
FROM annotation_import a JOIN relationship r ON r.id = a.target_ref
JOIN relationship_property p ON p.id = r.current_property_id
JOIN "transaction" t ON t.id = '0000000000B000000000000000'
WHERE a.target_kind = 'relationship';
--;;

UPDATE relationship AS r SET current_property_id = (
    SELECT id FROM annotation_import a WHERE a.target_kind = 'relationship' AND a.target_ref = r.id
) WHERE EXISTS (SELECT 1 FROM annotation_import a WHERE a.target_kind = 'relationship' AND a.target_ref = r.id);
--;;

INSERT INTO authorization_model_property
    (id, authorization_model_id, definition_json, metadata_json, created_at, created_by_transaction_id)
SELECT a.id, m.id, p.definition_json, a.metadata_json, t.created_at, t.id
FROM annotation_import a JOIN authorization_model m ON m.id = a.target_ref
JOIN authorization_model_property p ON p.id = m.current_property_id
JOIN "transaction" t ON t.id = '0000000000B000000000000000'
WHERE a.target_kind = 'authorization_model';
--;;

UPDATE authorization_model AS m SET current_property_id = (
    SELECT id FROM annotation_import a WHERE a.target_kind = 'authorization_model' AND a.target_ref = m.id
) WHERE EXISTS (SELECT 1 FROM annotation_import a WHERE a.target_kind = 'authorization_model' AND a.target_ref = m.id);
--;;

INSERT INTO external_annotation (target_kind, target_ref)
SELECT target_kind, target_ref FROM annotation_import WHERE target_kind IN ('resource', 'principal');
--;;

INSERT INTO external_annotation_property
SELECT a.id, a.target_kind, a.target_ref, a.metadata_json, t.created_at, t.id
FROM annotation_import a JOIN "transaction" t ON t.id = '0000000000B000000000000000'
WHERE a.target_kind IN ('resource', 'principal');
--;;

UPDATE external_annotation AS e SET current_property_id = (
    SELECT id FROM annotation_import a WHERE a.target_kind = e.target_kind AND a.target_ref = e.target_ref
);
--;;

DROP TABLE annotation_import;
--;;

DROP VIEW target_property_current;
--;;

DROP TABLE target_property;
