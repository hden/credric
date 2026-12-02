CREATE TABLE target_property (
    target_kind TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    scope TEXT NOT NULL CHECK (scope IN ('system', 'user', 'app')),
    owner_ref TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('label', 'attribute')),
    key_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    value_json TEXT CHECK (value_json IS NULL OR json_valid(value_json)),
    created_at TEXT NOT NULL,
    created_by_transaction_id TEXT NOT NULL REFERENCES "transaction" (id),
    CHECK (scope <> 'system' OR owner_ref = 'system'),
    PRIMARY KEY (target_kind, target_ref, scope, owner_ref, kind, key_id, revision)
);
--;;

INSERT INTO target_property (target_kind, target_ref, scope, owner_ref, kind, key_id, revision,
                             value_json, created_at, created_by_transaction_id)
SELECT m.target_kind, m.target_ref, m.scope, m.owner_ref, m.kind, m.key_id, p.revision,
       p.value_json, p.created_at, p.created_by_transaction_id
FROM metadata m JOIN metadata_property p ON p.metadata_id = m.id
UNION ALL
SELECT m.target_kind, m.target_ref, m.scope, m.owner_ref, m.kind, m.key_id, t.revision,
       NULL, t.created_at, t.created_by_transaction_id
FROM metadata m JOIN metadata_tombstone t ON t.metadata_id = m.id;
--;;

CREATE INDEX target_property_label ON target_property (target_kind, scope, owner_ref, key_id, value_json)
    WHERE kind = 'label' AND value_json IS NOT NULL;
--;;

CREATE VIEW target_property_current AS
SELECT p.target_kind, p.target_ref, p.scope, p.owner_ref, p.kind, p.key_id, p.revision, p.value_json
FROM target_property p
WHERE p.value_json IS NOT NULL
  AND NOT EXISTS (
      SELECT 1 FROM target_property newer
      WHERE newer.target_kind = p.target_kind AND newer.target_ref = p.target_ref
        AND newer.scope = p.scope AND newer.owner_ref = p.owner_ref
        AND newer.kind = p.kind AND newer.key_id = p.key_id
        AND newer.revision > p.revision
  );
--;;

-- Abort if the draft's pointers and the reconstructed current values disagree.
CREATE TABLE target_property_migration_check (
    mismatch INTEGER NOT NULL CHECK (mismatch = 0)
);
--;;

INSERT INTO target_property_migration_check
SELECT 1
FROM metadata m
LEFT JOIN metadata_property old ON old.id = m.current_property_id
LEFT JOIN target_property_current current
    ON current.target_kind = m.target_kind AND current.target_ref = m.target_ref
    AND current.scope = m.scope AND current.owner_ref = m.owner_ref
    AND current.kind = m.kind AND current.key_id = m.key_id
WHERE old.revision IS NOT current.revision
LIMIT 1;
--;;

DROP TABLE target_property_migration_check;
--;;

UPDATE metadata SET current_property_id = NULL;
--;;

DROP TABLE metadata_tombstone;
--;;

DROP TABLE metadata_property;
--;;

DROP TABLE metadata;
