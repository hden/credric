# Database design

The Immutable Document Store design uses an Atomic record for stable identity and a mutable pointer, Attributes for an immutable snapshot, Tombstone for an immutable deletion record, and Transaction for attribution. Credric uses the suffix `_property` for Attributes.

## Atomic records

### State and history

| Record | Responsibility |
|---|---|
| `<atom>` | Stable identity and lookup fields, plus `current_property_id` pointing to a property of the same atom. A null pointer represents absence. |
| `<atom>_property` | A complete immutable snapshot with its own ULID, an owner reference, a creation time, and a reference to its creating transaction. |
| `<atom>_tombstone` | An immutable deletion record with its own ULID, the owner reference, a creation time, and a reference to its deleting transaction. |
| `transaction` | One accepted write with the actor, client, timestamp, and idempotency key. |

To edit, insert the new property and move the pointer in one database transaction. To delete, insert a tombstone and clear the pointer in one database transaction. The expected property ID is the CAS token. An explicit null expectation matches an absent state. An omitted expectation skips the comparison. This is a comparison of the current state, so a grant followed by a revoke between two observations of absence still matches an explicit null.

Record IDs identify snapshots and deletion events. History joins those records to their creating transactions. Read history by recorded time, with the ULID providing a deterministic tie-break for equal times. The current pointer determines live state. The history display order carries no cross-process commit-order guarantee. A relationship retry uses the recorded transaction and its original outcome reference.

### Relationships and authorization rules

A relationship stores two external references and the relation key that joins them. A typed reference contains a qualified kind key, authority, and opaque external ID. The kind and relation keys are terms in the authorization model definition. Reserve the SQL suffix `_id` for row identities and their references. Use `target_kind_key`, `subject_kind_key`, `relation_key`, and `subject_relation_key` where those values occupy separate columns. Resource and principal existence remains with their external systems.

The model atom points to its current `authorization_model_property`. Replacing the definition creates a property and moves the pointer. A new relationship property records the exact model property used to validate it. When an imported record lacks that evidence, the reference is unknown. This follows the original design's `guarded-by` link and preserves which rules admitted a grant. The active model is the property selected by the pointer.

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

### Accepted writes and replay

The tenant database scopes each idempotency binding to the actor and client. A matching retry returns the outcome from the accepted transaction. A successful no-op records acceptance and leaves the pointer unchanged. A failed precondition leaves the transaction unaccepted.

Relationship writes return the property ID that resulted from the command, or null for an absent relationship. Metadata writes return the accepted transaction ID. Read the scope's metadata to get its current property ID. Edit history joins snapshots and tombstones to the transactions that created them.

### Schema upgrades

Migration 006 replaces generation tokens with property references. For previous relationship commands, it recovers the original result and expected property when the recorded request and old history identify them. Older receipts with no recoverable request remain available for audit and cannot safely replay a new command. The migration archives old model activations in their original transactions. The exact policy snapshot is unknown for imported relationships whose original rows did not record it.

Migration 007 records old key-level edits in their original transactions under `legacy_audit_json`. It imports current values into property snapshots under a system transaction. Legacy annotations with an opaque resource or principal address preserve that address. Current values attached to an unresolvable internal target remain in the historical audit data. New snapshots store all scoped keys together, and lists filter the current snapshots.

Use singular names in `snake_case`. Quote the physical table name `"transaction"` in SQL. The migration ledger's `position` orders schema migrations. It has no role in domain state or history. Generate the [physical schema and ERD](db/README.md) from the SQL migrations with `bb erd`.
