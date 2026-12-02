# Database naming and atomic records

The design starts with the Immutable Document Store model. Its Atomic record preserves identity and points to the current Attributes record. Attributes and Tombstone are immutable records with their own IDs. Each names the logical Transaction that created it.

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
