# Credric tenant database

## Tables

| Name | Columns | Comment | Type |
| ---- | ------- | ------- | ---- |
| [authorization_model](authorization_model.md) | 3 | Policy atom. The embedded library bootstraps one active policy per tenant. | table |
| [authorization_model_property](authorization_model_property.md) | 6 | Immutable policy definition read by the authorization evaluator. | table |
| [authorization_model_tombstone](authorization_model_tombstone.md) | 4 | Reserved for policy deletion. | table |
| [ragtime_migrations](ragtime_migrations.md) | 2 |  | table |
| [reference](reference.md) | 3 | A registered weak reference or the database reference, with a pointer to its current property. | table |
| [reference_property](reference_property.md) | 6 | Immutable snapshot of a reference’s scoped properties. | table |
| [relationship](relationship.md) | 10 | Stable tuple and its current state. External references require no master rows. | table |
| [relationship_property](relationship_property.md) | 7 | Immutable granted state, including scoped metadata. | table |
| [relationship_tombstone](relationship_tombstone.md) | 4 | Immutable revocation event. | table |
| [transaction](transaction.md) | 6 | Committed state change with caller and replay context. | table |

## Relations

```mermaid
erDiagram

"authorization_model" }o--o| "authorization_model_property" : "FOREIGN KEY (id, current_property_id) REFERENCES authorization_model_property (authorization_model_id, id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"authorization_model_property" }o--|| "authorization_model" : "FOREIGN KEY (authorization_model_id) REFERENCES authorization_model (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"authorization_model_property" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"authorization_model_tombstone" }o--|| "authorization_model" : "FOREIGN KEY (authorization_model_id) REFERENCES authorization_model (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"authorization_model_tombstone" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"reference" }o--o| "reference_property" : "FOREIGN KEY (target_kind, target_ref, current_property_id) REFERENCES reference_property (target_kind, target_ref, id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"reference_property" }o--|| "reference" : "FOREIGN KEY (target_kind, target_ref) REFERENCES reference (target_kind, target_ref) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"reference_property" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship" }o--|| "authorization_model" : "FOREIGN KEY (authorization_model_id) REFERENCES authorization_model (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship" }o--o| "relationship_property" : "FOREIGN KEY (id, current_property_id) REFERENCES relationship_property (relationship_id, id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_property" }o--|| "authorization_model_property" : "FOREIGN KEY (authorization_model_id, guarded_by_property_id) REFERENCES authorization_model_property (authorization_model_id, id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_property" }o--|| "relationship" : "FOREIGN KEY (relationship_id, authorization_model_id) REFERENCES relationship (id, authorization_model_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_property" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_tombstone" }o--|| "relationship" : "FOREIGN KEY (relationship_id) REFERENCES relationship (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_tombstone" }o--|| "transaction" : "FOREIGN KEY (created_by_transaction_id) REFERENCES transaction (id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"

"authorization_model" {
  TEXT created_at
  TEXT current_property_id FK
  TEXT id PK
}
"authorization_model_property" {
  TEXT authorization_model_id FK
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT definition_json
  TEXT id PK
  TEXT metadata_json
}
"authorization_model_tombstone" {
  TEXT authorization_model_id FK
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT id PK
}
"ragtime_migrations" {
  varchar__32_ created_at
  varchar__255_ id PK
}
"reference" {
  TEXT current_property_id FK
  TEXT target_kind PK
  TEXT target_ref PK
}
"reference_property" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT id PK
  TEXT metadata_json
  TEXT target_kind FK
  TEXT target_ref FK
}
"relationship" {
  TEXT authorization_model_id FK
  TEXT created_at
  TEXT current_property_id FK
  TEXT id PK
  TEXT relation_key
  TEXT subject_kind_key
  TEXT subject_ref
  TEXT subject_relation_key
  TEXT target_kind_key
  TEXT target_ref
}
"relationship_property" {
  TEXT authorization_model_id FK
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT guarded_by_property_id FK
  TEXT id PK
  TEXT metadata_json
  TEXT relationship_id FK
}
"relationship_tombstone" {
  TEXT created_at
  TEXT created_by_transaction_id FK
  TEXT id PK
  TEXT relationship_id FK
}
"transaction" {
  TEXT actor_ref
  TEXT client_ref
  TEXT created_at
  TEXT id PK
  TEXT idempotency_key
  TEXT intent_json
}
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
