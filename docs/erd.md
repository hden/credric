# Tenant database ERD

Generated from the SQL migrations by `bb erd`.

```mermaid
erDiagram

"authorization_model" }o--o| "model_revision" : "FOREIGN KEY (model_id, active_revision) REFERENCES model_revision (model_id, revision) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"idempotency_receipt" }o--o| "operation_transaction" : "FOREIGN KEY (transaction_id) REFERENCES operation_transaction (transaction_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"metadata_entry" }o--o| "metadata_version" : "FOREIGN KEY (entry_id, current_generation) REFERENCES metadata_version (entry_id, generation) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"metadata_version" }o--|| "metadata_entry" : "FOREIGN KEY (entry_id) REFERENCES metadata_entry (entry_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"metadata_version" }o--|| "operation_transaction" : "FOREIGN KEY (transaction_id) REFERENCES operation_transaction (transaction_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"model_activation" }o--|| "authorization_model" : "FOREIGN KEY (model_id) REFERENCES authorization_model (model_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"model_activation" }o--|| "model_revision" : "FOREIGN KEY (model_id, revision) REFERENCES model_revision (model_id, revision) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"model_activation" }o--|| "operation_transaction" : "FOREIGN KEY (transaction_id) REFERENCES operation_transaction (transaction_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"model_revision" }o--|| "authorization_model" : "FOREIGN KEY (model_id) REFERENCES authorization_model (model_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"model_revision" }o--|| "operation_transaction" : "FOREIGN KEY (transaction_id) REFERENCES operation_transaction (transaction_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship" }o--|| "authorization_model" : "FOREIGN KEY (model_id) REFERENCES authorization_model (model_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship" }o--o| "relationship_version" : "FOREIGN KEY (relationship_id, current_generation) REFERENCES relationship_version (relationship_id, generation) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_version" }o--|| "operation_transaction" : "FOREIGN KEY (transaction_id) REFERENCES operation_transaction (transaction_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"
"relationship_version" }o--|| "relationship" : "FOREIGN KEY (relationship_id) REFERENCES relationship (relationship_id) ON UPDATE NO ACTION ON DELETE NO ACTION MATCH NONE"

"authorization_model" {
  INTEGER active_revision FK
  INTEGER generation
  TEXT model_id PK
}
"idempotency_receipt" {
  TEXT actor_ref PK
  TEXT client_ref PK
  TEXT expires_at
  TEXT idempotency_key PK
  TEXT intent_json
  TEXT outcome_json
  TEXT transaction_id FK
}
"metadata_entry" {
  INTEGER current_generation FK
  TEXT entry_id PK
  TEXT entry_kind
  INTEGER generation
  TEXT key_name
  TEXT owner_key
  TEXT scope
  TEXT target_key
  TEXT target_kind
}
"metadata_version" {
  TEXT entry_id PK
  INTEGER generation PK
  TEXT kind
  TEXT transaction_id FK
  TEXT value_json
}
"model_activation" {
  INTEGER generation PK
  TEXT model_id PK
  INTEGER revision FK
  TEXT transaction_id FK
}
"model_revision" {
  TEXT definition_json
  TEXT model_id PK
  INTEGER revision PK
  TEXT transaction_id FK
}
"operation_transaction" {
  TEXT actor_ref
  TEXT client_ref
  TEXT recorded_at
  TEXT request_id
  TEXT transaction_id PK
}
"relationship" {
  INTEGER current_generation FK
  INTEGER generation
  TEXT model_id FK
  TEXT relation_name
  TEXT relationship_id PK
  TEXT subject_ref
  TEXT subject_relation
  TEXT subject_type
  TEXT target_ref
  TEXT target_type
}
"relationship_version" {
  INTEGER generation PK
  TEXT kind
  TEXT relationship_id PK
  TEXT transaction_id FK
}
"schema_migration" {
  TEXT checksum
  TEXT id
  INTEGER position
}
"tenant" {
  INTEGER singleton
  TEXT tenant_id
}
```
