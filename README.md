# Credric

Credric is an embeddable relationship-based authorization library for multi-tenant applications. Each tenant has its own logical Turso database. Applications define their own resource types, principal types, roles, and permissions.

## Try the prototype

The prototype requires JDK 25, Clojure CLI, and [Souther 0.5.0](https://github.com/souther-lang/souther/releases/tag/v0.5.0). From the repository root, compile the Souther model and its examples before running the Clojure suite.

```sh
souther compile -d target/souther model/authorization.sou model/authorization.examples.sou
clojure -M:test
```

The prototype opens a separate in-memory store for each tenant and covers relationship writes, permission checks, and relationship history.

```clojure
(require '[credric.core :as credric]
         '[credric.memory :as memory])

(def tenant
  (memory/store
   {:relations {[:docs/report :docs/editor] #{[:identity/user nil]}}
    :permissions {[:docs/report :docs/edit] {:direct #{:docs/editor}}}}))

(def aya {:type :identity/user :authority "https://identity.example/" :id "aya"})
(def report {:type :docs/report :authority "reports.example" :id "42"})
(def grant {:target report :relation :docs/editor :subject aya})

(credric/write! tenant {:actor aya}
                {:operation :put :relationship grant :idempotency-key "grant-42"})
(credric/check tenant {:principal aya :resource report :permission :docs/edit})
;; => {:allowed true}

(credric/write! tenant {:actor aya}
                {:operation :delete :relationship grant :idempotency-key "revoke-42"})
(credric/history tenant grant)
;; => the grant version and the revocation tombstone with their transactions
```

The prototype is for trusted in-process use. The host authenticates the actor and authorizes calls to the write and history APIs. The actor and client context must come from the host's authentication boundary. The principal passed to `check` is the subject of the requested decision.

## Model and boundaries

- Resources and principals are external references. The resource service owns resource existence. The identity provider owns principal identity. An OIDC user reference uses the verified issuer and subject. An external reference can participate in a relationship without a master row.
- A grant is a relationship that binds a principal or a subject set to a resource through a declared role relation. Parent links and group membership are relationships too. Only the model's permission rules determine what a relation permits. Qualified names identify application-defined types, relations, permissions, and metadata keys.
- The authorization domain distinguishes a direct subject from a named set of subjects, such as a group’s members. The JVM adapter constructs those domain values with generated Souther decoders and applies the declared relation constraint using [admitSubject](model/authorization.sou). Souther checks the [executable examples](model/authorization.examples.sou) at compile time. Pure Clojure evaluates permission rules over the relationship graph.
- The write path handles the request and storage contract. It checks idempotency receipts and expected generations and decides when to append an immutable version or tombstone. A successful change advances the current-state pointer and its generation. The transaction records the actor and optional API client. A matching replay returns the recorded outcome, even after later changes. An already-satisfied write creates no version. The in-memory adapter commits the state and receipt together with CAS.
- Credric-issued identifiers use canonical uppercase monotonic ULIDs. The prototype issues transaction IDs. The same convention applies to persistent relationship and metadata row IDs when the storage adapter issues them. External resource and principal IDs and caller-supplied idempotency keys keep their original formats. ULIDs sort by allocation within a running process. Commit order and compare-and-set use the stored transaction or generation state.
- API failures use Cognitect Anomalies categories and qualified error codes. A successful permission check can return `{:allowed false}`.

## Reads and writes

`check` evaluates the model and active relationships from a snapshot. Writes manage receipts, version history, and current state in a single transaction. The prototype derives both views from the same store. A separate read projection can be added when query patterns justify it. Authorization checks that require a recent revocation need a snapshot that includes that change.

## Persistence and deployment

The [initial SQL migration](resources/migrations/001-initial.up.sql) installs the physical schema for one tenant DB. It includes current state, versions, transactions, receipts, and metadata scoped to `system`, `user`, or `app`. Metadata attaches to a stable target key, so an external reference can carry labels before it appears in a relationship.

### Database migrations

`credric.migrations/migrate!` takes capabilities for one database. The [ordered manifest](resources/migrations.edn) declares the shipped migrations. Inside the adapter's serialized write transaction, the migrator checks the applied IDs and SHA-256 checksums, runs the pending SQL, and records it in `schema_migration`. A rerun with the same manifest is a no-op. Edit the schema by appending a migration, using a line containing only `--;;` to delimit SQL statements.

Enable foreign-key enforcement on each database connection before beginning a migration. Standalone deployment should run the migrator at the tenant's commit authority before serving against the upgraded schema. In an embedded deployment the host can call the same entry point. Replicas receive schema changes through synchronization. Changes to a tenant's authorization rules still go through model revisions and activation.

The manifest and ledger follow [Duct's migration component](https://duct-framework.org/docs/#_sql_migrations) and [Ragtime's ordered migration model](https://github.com/weavejester/ragtime). The runner uses this project's transaction capability so one connection can commit or roll back both DDL and ledger entries. The tests exercise that contract with SQLite JDBC.

| Planned entry point | How it uses the Clojure core |
|---|---|
| Embedded JVM library | Calls the core in-process with a local Turso adapter using `coffi`. Java and Kotlin can share the same implementation through a JVM facade. |
| Standalone server | Adapts REST requests to the same operations. All mutations require `Idempotency-Key`. The adapter supplies authenticated context. |
| Combined deployment | Keeps copies of one logical tenant DB in sync through Turso Cloud or `linear`. The initial design uses one commit authority per tenant and allows local checks against a synchronized snapshot. A caller requiring a just-committed revocation needs a sufficiently recent snapshot or a check at the commit authority. |
| Future Node.js library | Shares portable logic through ClojureScript, uses the Node Turso SDK for persistence, and verifies behavior against the same fixtures as the JVM implementation. |

The native Turso adapter, persistent metadata and model activation APIs, REST server, and sync are implementation work beyond this prototype. The native adapter needs an integration test for atomic receipt, history, and generation updates. The graph evaluator currently reads the in-memory snapshot. The planned persistent path uses recursive CTEs for traversals where the model permits them.
