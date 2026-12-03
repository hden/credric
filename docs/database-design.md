# Database design

- Each tenant has its own TursoDB database. The host selects the database.
- Relationships store weak references. Grants, permission checks, and history queries work without registering resources or principals. Register a reference to attach metadata, which lives in its property.
- An atom points to its current immutable property. Conditional writes compare that pointer. Revocation clears it and appends a tombstone.
- Each state-changing request records one transaction with its actor. Properties and tombstones refer to that transaction. A no-op leaves the audit log untouched.

[Initial migration](../resources/migrations/001-init.up.sql) · [Generated ERD](db/README.md)
