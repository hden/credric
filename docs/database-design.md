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

`authorization_model`, `relationship`, and `metadata` are atoms. The relationship's tuple is its stable lookup key. Its property records presence, and its tombstone records revocation. `tenant` is the identity of the tenant database. Tenant metadata uses the same metadata atom as other targets.

The physical table name is `transaction`. Quote it as `"transaction"` in SQL. Runtime query builders use HoneySQL with identifier quoting and bound values. Migration DDL remains ordered SQL.

## Accepted writes and replay

The tenant database scopes the key. Within it, the transaction binds the actor, client, and idempotency key to the normalized intent for the life of the record. A matching retry resolves to the same transaction. Reusing the key for another intent is a conflict.

Commit the transaction, immutable records, and atom pointer updates together. A successful no-op records acceptance without adding a property or tombstone. The transaction stores write facts, including whether it changed state and the generation when applicable. The API constructs its response from those facts. A failed precondition rolls back without accepting the transaction.

The upgrade from the initial draft preserves existing atom IDs, transaction IDs, and recorded history. Imported records whose old rows had no ID use reserved epoch-zero IDs. The upgrade preserves known creation times and leaves an unknown transaction timestamp empty.

Generate the [physical schema and ERD](db/README.md) from the SQL migrations with `bb erd`.
