# Credric tenant database

## Tables

| Name | Columns | Comment | Type |
| ---- | ------- | ------- | ---- |
| [data_model](data_model.md) | 4 | Policy atom. The embedded library bootstraps one active policy per tenant. | table |
| [data_model_activation](data_model_activation.md) | 6 | Records the policy revision activated at bootstrap. | table |
| [data_model_property](data_model_property.md) | 6 | Immutable policy definition read by the authorization evaluator. | table |
| [data_model_tombstone](data_model_tombstone.md) | 5 | Reserved for policy deletion. | table |
| [metadata](metadata.md) | 10 | Reserved for the metadata API. Metadata properties attach to target references. | table |
| [metadata_property](metadata_property.md) | 6 |  | table |
| [metadata_tombstone](metadata_tombstone.md) | 5 |  | table |
| [relationship](relationship.md) | 11 | Stable tuple and its current state. External references require no master rows. | table |
| [relationship_property](relationship_property.md) | 5 | Immutable grant revision. | table |
| [relationship_tombstone](relationship_tombstone.md) | 5 | Immutable revoke revision. | table |
| [schema_migration](schema_migration.md) | 3 |  | table |
| [tenant](tenant.md) | 2 | Singleton tenant identity, checked when the library opens the database. | table |
| [transaction](transaction.md) | 9 | Accepted write, including successful no-ops, with caller and replay context. | table |

## Relations

```mermaid
erDiagram

"data_model" }o--o| "data_model_property" : "FOREIGN KEY (id, current_property_id) REFERENCES data_model_property (data_model_id, id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"data_model_activation" }o--|| "data_model" : "FOREIGN KEY (data_model_id) REFERENCES data_model (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"data_model_activation" }o--|| "data_model_property" : "FOREIGN KEY (data_model_id, data_model_property_id) REFERENCES data_model_property (data_model_id, id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"data_model_activation" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"data_model_property" }o--|| "data_model" : "FOREIGN KEY (data_model_id) REFERENCES data_model (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"data_model_property" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"data_model_tombstone" }o--|| "data_model" : "FOREIGN KEY (data_model_id) REFERENCES data_model (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"data_model_tombstone" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"metadata" }o--o| "metadata_property" : "FOREIGN KEY (id, current_property_id, generation) REFERENCES metadata_property (metadata_id, id, revision) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"metadata_property" }o--|| "metadata" : "FOREIGN KEY (metadata_id) REFERENCES metadata (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"metadata_property" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"metadata_tombstone" }o--|| "metadata" : "FOREIGN KEY (metadata_id) REFERENCES metadata (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"metadata_tombstone" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship" }o--|| "data_model" : "FOREIGN KEY (data_model_id) REFERENCES data_model (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship" }o--o| "relationship_property" : "FOREIGN KEY (id, current_property_id, generation) REFERENCES relationship_property (relationship_id, id, revision) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_property" }o--|| "relationship" : "FOREIGN KEY (relationship_id) REFERENCES relationship (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_property" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_tombstone" }o--|| "relationship" : "FOREIGN KEY (relationship_id) REFERENCES relationship (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_tombstone" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"

"data_model" {
  TEXT created_at
  TEXT current_property_id FK
  INTEGER generation
  TEXT id PK
}
"data_model_activation" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT data_model_id FK
  TEXT data_model_property_id FK
  INTEGER generation
  TEXT id PK
}
"data_model_property" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT data_model_id FK
  TEXT definition_json
  TEXT id PK
  INTEGER revision
}
"data_model_tombstone" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT data_model_id FK
  TEXT id PK
  INTEGER revision
}
"metadata" {
  TEXT created_at
  TEXT current_property_id FK
  INTEGER generation FK
  TEXT id PK
  TEXT key_id
  TEXT kind
  TEXT owner_ref
  TEXT scope
  TEXT target_kind
  TEXT target_ref
}
"metadata_property" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT id PK
  TEXT metadata_id FK
  INTEGER revision
  TEXT value_json
}
"metadata_tombstone" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT id PK
  TEXT metadata_id FK
  INTEGER revision
}
"relationship" {
  TEXT created_at
  TEXT current_property_id FK
  TEXT data_model_id FK
  INTEGER generation FK
  TEXT id PK
  TEXT relation_id
  TEXT subject_ref
  TEXT subject_relation_id
  TEXT subject_type_id
  TEXT target_ref
  TEXT target_type_id
}
"relationship_property" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT id PK
  TEXT relationship_id FK
  INTEGER revision
}
"relationship_tombstone" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT id PK
  TEXT relationship_id FK
  INTEGER revision
}
"schema_migration" {
  TEXT checksum
  TEXT id
  INTEGER position
}
"tenant" {
  TEXT id PK
  INTEGER singleton
}
"transaction" {
  TEXT actor_ref
  INTEGER changed
  TEXT client_ref
  TEXT created_at
  INTEGER generation
  TEXT id PK
  TEXT idempotency_key
  TEXT intent_json
  TEXT request_id
}
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
