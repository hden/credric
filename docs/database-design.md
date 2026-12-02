# Database design

The Immutable Document Store design uses an Atomic record for stable identity and a mutable pointer, Attributes for an immutable snapshot, Tombstone for an immutable deletion record, and Transaction for attribution. Credric uses the suffix `_property` for Attributes.

## Proposed model

### State and history

| Record | Responsibility |
|---|---|
| `<atom>` | Stable identity and lookup fields, plus `current_property_id` pointing to a property of the same atom. A null pointer represents absence. |
| `<atom>_property` | A complete immutable snapshot with its own ULID, an owner reference, a creation time, and a reference to its creating transaction. |
| `<atom>_tombstone` | An immutable deletion record with its own ULID, the owner reference, a creation time, and a reference to its deleting transaction. |
| `transaction` | One accepted write with the actor, client, timestamp, and idempotency key. |

To edit, insert the new property and move the pointer in one database transaction. To delete, insert a tombstone and clear the pointer in one database transaction. The expected property ID is the CAS token. An explicit null expectation matches an absent state. An omitted expectation skips the comparison. This is a comparison of the current state, so a grant followed by a revoke between two observations of absence still matches an explicit null. Keeping that distinction would be a separate API requirement.

Record IDs identify snapshots and deletion events. History joins those records to their creating transactions. Read history by recorded time, with the ULID providing a deterministic tie-break for equal times. The current pointer determines live state. The history display order carries no cross-process commit-order guarantee. Integer version counters and predecessor links are unnecessary for these operations. A retry uses the recorded transaction and its outcome reference, including when the outcome is absence.

### Relationships and authorization rules

A relationship stores two external references and the relation key that joins them. A typed reference contains a qualified kind key, authority, and opaque external ID. The kind and relation keys are terms in the authorization model definition. Reserve the SQL suffix `_id` for row identities and their references. Use `target_kind_key`, `subject_kind_key`, `relation_key`, and `subject_relation_key` where those values occupy separate columns. Resource and principal existence remains with their external systems.

The model atom points to its current `authorization_model_property`. Replacing the definition creates a property and moves the pointer. A new relationship property records the exact model property used to validate it. When an imported record lacks that evidence, the reference is unknown. This follows the original design's `guarded-by` link and preserves which rules admitted a grant. A draft and publish workflow could give activation an independent meaning. The current bootstrap and check API need only the pointer.

```mermaid
erDiagram
    relationship ||--o{ relationship_property : owns
    relationship |o--o| relationship_property : current_property_id
    relationship ||--o{ relationship_tombstone : owns
    authorization_model ||--o{ authorization_model_property : owns
    authorization_model |o--o| authorization_model_property : current_property_id
    authorization_model_property |o--o{ relationship_property : guarded_by
    transaction ||--o{ relationship_property : creates
    transaction ||--o{ relationship_tombstone : creates
    transaction ||--o{ authorization_model_property : creates
```

### Metadata

A Credric-owned target stores its scoped metadata maps in its property snapshot. A label edit creates a new snapshot and has the same audit path as the target's other edits. Role and permission declarations store their metadata with the model property that defines them. `system`, `user`, and `app` scopes retain their owner and qualified keys.

For Resource and Principal references, the tenant stores an optional metadata snapshot keyed by the external reference. The first edit creates storage for the reference's annotations. The application can use the external reference for authorization without creating that storage. Listing can filter current snapshots by a qualified label key and value. A derived index is an implementation option if direct filtering proves insufficient.

### Migration boundary

The current schema and library expose integer generation tokens and store per-key metadata history. A migration to this model needs to preserve the existing audit records and map previous replay outcomes to their original state where that state is recoverable. It also changes the write precondition from a generation number to a property ID. The physical ERD below continues to describe the shipped schema.

## Current implementation

Apply the [display-name, ID, and reference rules](vocabulary.md) before naming tables and columns. Use singular table names in `snake_case`. `metadata` is a mass noun. In Credric, `_property` is the singular table suffix for the immutable Attributes record in that model.

| Table form | Meaning of a row |
|---|---|
| `<atom>` | Stable identity, stable lookup keys, and the mutable `current_property_id` pointer. |
| `<atom>_property` | An immutable state record with its own ID and a reference to its atom. |
| `<atom>_tombstone` | An immutable deletion record with its own ID and a reference to its atom. |
| `<atom>_<event>` | A specific immutable action, such as activating a particular authorization model property. |
| `transaction` | One accepted application-level write with the actor, client, request context, and idempotency key. |

Records have an `id` primary key. Use `<table>_id` for a foreign key and `created_by_transaction_id` for the transaction that created an immutable record. Use `*_ref` for references, `*_id` for machine identifiers, and `display_name` for human-readable text. Timestamps use `*_at`. New Credric-issued IDs are monotonic ULIDs. Each record has `created_at` when its creation time is known.

A write appends a property and points the atom at that property's ID. A delete appends a tombstone and clears the pointer. The composite pointer constraint ensures the property belongs to that atom. The atom's generation advances on either change so a CAS can distinguish two absent states. Authored authorization model properties also have a definition revision. The authorization model generation tracks activation, and `authorization_model_activation` records which property took effect. An authorization model tombstone records the generation at which the atom became absent.

`authorization_model` and `relationship` are atoms. The relationship's tuple is its stable lookup key. Its property records presence, and its tombstone records revocation. `tenant` is the identity of the tenant database.

The physical table name is `transaction`. Quote it as `"transaction"` in SQL. Runtime query builders use HoneySQL with identifier quoting and bound values. Migration DDL remains ordered SQL.

## Target metadata

A target exposes metadata as maps grouped by scope and owner. Properties authored as part of an authorization model revision stay with that revision. Independently editable annotations, including annotations on relationships and policy definitions, use the same target property storage as annotations on external references. A metadata update leaves the relationship generation and active authorization policy unchanged. Resource and principal reference annotations can be recorded before either participates in a relationship.

`target_property` stores immutable changes keyed by target, scope, owner, property kind, qualified key, and per-key revision. Each accepted patch groups its changes under one logical transaction. The transaction records the actor and client. Key revisions order changes to that key, while a transaction records which keys changed together. SQL NULL denotes removal and JSON `null` denotes a value. The target is interpreted by its kind. Credric-owned targets use their Credric identifiers, and external targets use qualified references. An external reference identifies the annotation address within the tenant. Searches return matching references with no guarantee of uniqueness or existence in the source system.

`target_property_current` derives the current maps and listing candidates. For each property it exposes the latest revision if that revision has a value. The label index supports narrowing by target kind, scope, owner, and key before checking the latest revision. List operations also apply caller visibility and any target lifecycle checks. The schema provides storage, history, and the current view. Metadata API authorization and patch handling remain to be implemented.

## Accepted writes and replay

The tenant database scopes the key. Within it, the transaction binds the actor, client, and idempotency key to the normalized intent for the life of the record. A matching retry resolves to the same transaction. Reusing the key for another intent is a conflict.

Commit the transaction, immutable records, and atom pointer updates together. A successful no-op records acceptance without adding a property or tombstone. The transaction stores write facts, including whether it changed state and the generation when applicable. The API constructs its response from those facts. A failed precondition rolls back without accepting the transaction.

The upgrade from the initial draft preserves existing atom IDs, transaction IDs, and recorded history. Imported records whose old rows had no ID use reserved epoch-zero IDs. The upgrade preserves known creation times and leaves an unknown transaction timestamp empty.

Generate the [physical schema and ERD](db/README.md) from the SQL migrations with `bb erd`.
