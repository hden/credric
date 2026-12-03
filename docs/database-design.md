# Database design

- One TursoDB database per tenant. The host selects the database. Tenant metadata belongs to that database.
- A relationship stores weak references and model keys. Grants, permission checks, and relationship history work without registering resources or principals. Register a reference explicitly to attach metadata to it.
- An atom's current property is a pointer to an immutable snapshot. A conditional write compares that pointer. Revocation appends a tombstone and clears the pointer. Snapshots and tombstones reference the transaction that recorded the actor and request. A grant also references the model property that admitted it. Model publication checks active relationships before moving its pointer. A no-op leaves the audit log untouched.
- Metadata lives in the target's property. The database and registered weak references store their state in `reference` and `reference_property`. Registration records the address at which Credric stores metadata and makes no claim about the external object's existence.

The [generated ERD](db/README.md) describes the physical schema. Regenerate it with `bb erd`.

`resources/schema.sql` initializes a new database. Tests and ERD generation load it into fresh TursoDB files.

`bb check` verifies weak-reference traversal, property ownership, and revocation history, then checks for ERD drift. The toolchain is JDK 25, Clojure CLI, Babashka, and tbls 1.97.0.
