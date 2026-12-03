# Database design

- One TursoDB database per tenant. The host selects the database. Tenant metadata belongs to that database.
- A relationship stores weak references and model keys. Grants, permission checks, and relationship history work without registering resources or principals. Register a reference explicitly to attach metadata to it.
- An atom's current property is a pointer to an immutable snapshot. A conditional write compares that pointer. Revocation appends a tombstone and clears the pointer. Snapshots and tombstones reference the transaction that recorded the actor and request. A grant also references the model property that admitted it. Model publication checks active relationships before moving its pointer. A no-op leaves the audit log untouched.
- Metadata lives in the target's property. The database and registered weak references store their state in `reference` and `reference_property`. Registration records the address at which Credric stores metadata and makes no claim about the external object's existence.

The [generated ERD](db/README.md) describes the physical schema. Regenerate it with `bb erd`.

`resources/schema.sql` initializes a new TursoDB. Tests copy a checkpointed image of that schema into a private file per test. ERD generation reads a fresh database initialized from the same SQL.

The Turso adapter owns the JDBC connection and transaction mechanics. The caller chooses the tenant file and the work that belongs in each transaction. Public adapter functions take `[arg-map]` or `[target arg-map]`. `with-connection` takes `[arg-map]`.

Reads and writes use kebab-case keywords in HoneySQL maps. HoneySQL renders them as quoted snake_case SQL identifiers. SQL function calls use database spellings such as `:json_array`. The adapter binds values through JDBC and returns kebab-case row keys. Raw SQL is reserved for the checked-in DDL and fixed database control commands.

The adapter reports JDBC failures as exceptions with `cognitect.anomalies/category` and `cognitect.anomalies/message` in their data.

The lint run used by CI and the Git hooks checks those signatures and flags JDBC class references outside the adapter.

Kaocha checks the Turso query plan for every read through the tenant fixture. Table and full-index scans fail. Recursive work-table scans are allowed. Use a query budget on operations that process multiple rows. The hierarchy lookups each have a budget of one read.

`bb check` compiles `src` with clj-check, runs the database tests, and checks for ERD drift. `bb compile-check` runs the compile check on its own. The toolchain is JDK 25, Clojure CLI, Babashka, and tbls 1.97.0.
