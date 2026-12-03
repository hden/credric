# Credric

Credric is an embeddable relationship-based authorization library for multi-tenant applications. Each tenant has its own logical Turso database. Applications define their own resource types, principal types, roles, and permissions.

## Try the prototype

With JDK 25, Clojure CLI, Babashka, and [Souther 0.5.0](https://github.com/souther-lang/souther/releases/tag/v0.5.0), run:

```sh
bb test
```

This compiles the Souther models and examples before running the Clojure suite with [Kaocha](https://cljdoc.org/d/lambdaisland/kaocha/1.91.1392).

Open one embedded TursoDB file per tenant. `open!` applies the bundled migrations and stores the initial policy on first open. Use `with-open` to release the JDBC connection.

```clojure
(require '[credric.core :as credric]
         '[credric.turso :as turso])

(def model
  {:relations {[:docs/report :docs/editor] #{[:identity/user nil]}}
   :permissions {[:docs/report :docs/edit] {:direct #{:docs/editor}}}})

(def aya {:type :identity/user :authority "https://identity.example/" :id "aya"})
(def report {:type :docs/report :authority "reports.example" :id "42"})
(def grant {:target report :relation :docs/editor :subject aya})

(with-open [tenant (turso/open! "acme.db" {:model model})]
  (credric/write! tenant {:actor aya}
                  {:operation :put :relationship grant :idempotency-key "grant-42"}))

(with-open [tenant (turso/open! "acme.db")]
  (credric/check tenant {:principal aya :resource report :permission :docs/edit})
  ;; => {:allowed true}

  (credric/write! tenant {:actor aya}
                  {:operation :delete :relationship grant :idempotency-key "revoke-42"})
  (credric/history tenant grant))
;; => the grant version and the revocation tombstone with their transactions
```

Run the JVM with `--enable-native-access=ALL-UNNAMED` for the official Turso JDBC driver. Reuse the opened handle for requests to that tenant. The host routes each tenant to its own database.

The prototype is for trusted in-process use. The host authenticates the actor and authorizes calls to the write and history APIs. The actor and client context must come from the host's authentication boundary. The principal passed to `check` is the subject of the requested decision.

## Model and boundaries

- Resources and principals are external references. The resource service owns resource existence. The identity provider owns principal identity. An OIDC user reference uses the verified issuer and subject. An external reference can participate in a relationship without a master row.
- A grant is a relationship that binds a principal or a subject set to a resource through a declared role relation. Parent links and group membership are relationships too. Only the model's permission rules determine what a relation permits. Qualified IDs identify application-defined types, relations, permissions, and metadata keys.
- [Souther identity primitives](model/primitives/identity.sou) distinguish a Credric-issued ULID, a deployment's tenant ID, qualified machine IDs, human display names, external references, and optional aliases for alternate external IDs. The [vocabulary](docs/vocabulary.md) defines each term. [The authorization model](model/domain/authorization.sou) composes these into principals, resource references, roles, permissions, and grants. A role describes its resource type and permitted subject forms. A grant identifies its tenant, role, resource, and direct subject or subject set.
- Identifier input rejects whitespace, Unicode controls and format characters, default-ignorable code points, and malformed surrogate values. Visible Unicode is allowed. External IDs retain their original code-point sequence for equality. The same input rule applies to caller-supplied idempotency keys.
- The prototype calls Souther's `admitSubject` for generic relationship writes. The composed `grantRole` behavior specifies role grants and is exercised by the [Souther examples](model/domain/authorization.examples.sou). Pure Clojure evaluates permissions over the relationship graph.
- The write path checks the idempotency key on the accepted transaction and compares the expected property ULID when supplied. It commits the transaction with any new property or tombstone and pointer update. A no-op writes no rows. A matching replay of a committed change returns the result derived from its original transaction.
- Credric-issued identifiers use canonical uppercase monotonic ULIDs. The embedded library issues IDs for transactions, relationships, policy atoms, and their immutable records. External resource and principal IDs and caller-supplied idempotency keys keep their original formats. ULIDs sort by allocation within a running process. Compare-and-set uses the atom’s current property pointer.
- API failures use Cognitect Anomalies categories and qualified error codes. A successful permission check can return `{:allowed false}`.

## Reads and writes

`check` evaluates the model and active relationships from a snapshot. Writes manage accepted commands, immutable history, and current state in a single transaction. The prototype derives both views from the same store. A separate read projection can be added when query patterns justify it. Authorization checks that require a recent revocation need a snapshot that includes that change.

## Persistence and deployment

The [authorization policy vocabulary](docs/vocabulary.md#authorization) describes the contents of the current `authorization_model` table. The [database naming rules](docs/database-design.md) define atom, property, tombstone, and transaction records. The [SQL migrations](resources/migrations.edn) install the physical schema for one tenant DB, including metadata scoped to `system`, `user`, or `app`. Metadata is stored in property snapshots. An external reference can carry labels after explicit metadata registration.

### Models and authorization queries

`current-model` returns the active model and its property ID. `preview-model` evaluates supplied `check` inputs against the active and candidate models on the same snapshot. `publish-model!` requires that property ID as `:expected-property-id` and an idempotency key. It checks the compatibility of active relationships and changes the pointer in the same transaction. Candidate models use the same format as the initial model.

`read-relationships` filters active stored relationships by `:target`, `:subject`, `:relation`, or `:subject-relation`. An explicit nil subject relation selects direct references. `filter-resources` filters a host-supplied sequence of `:candidates` by the requested principal and permission.

### Conditional writes and metadata

For a relationship write, use `:expected-property-id` with a property ULID or explicit `nil` to require an absent state. Omit the key for an unconditional write. The result includes `:property-id` for the state the command left behind.

```clojure
(def caller {:actor aya
             :client {:type :identity/service :authority "apps.example" :id "billing"}})
(def target {:kind :resource :ref report})

(with-open [tenant (turso/open! "acme.db")]
  (credric/register-reference! tenant caller {:target target :idempotency-key "register-report-42"})
  (credric/patch-metadata! tenant caller
                           {:target target :scope :app :property-kind :label
                            :set {:billing/cost-center "finance"}
                            :idempotency-key "label-report-42"})
  (credric/list-metadata tenant caller
                         {:kind :resource :scope :app :property-kind :label
                          :key :billing/cost-center :value "finance"}))
```

`get-metadata` returns the property ULID and the selected scope's maps. `metadata-history` returns changes and their recorded actor and client. Patch requests accept `:set` and `:remove`, with an optional property precondition. List requests accept a key and an optional value. The trusted host authorizes access to targets and listing operations. The library derives the scope owner from the authenticated user or API client. System scope requires trusted context with `:system? true`.

### Database migrations

`credric.migrations/migrate!` takes capabilities for one database. The [ordered manifest](resources/migrations.edn) declares the initial schema. The squashed baseline requires a fresh database. The migration ledger rejects databases created by earlier draft schemas. Inside the adapter's serialized write transaction, the migrator checks the applied IDs and SHA-256 checksums, runs the pending SQL, and records it in `schema_migration`. A rerun with the same manifest is a no-op. Edit the schema by appending a migration, using a line containing only `--;;` to delimit SQL statements.

Enable foreign-key enforcement on each database connection before beginning a migration. Standalone deployment should run the migrator at the tenant's commit authority before serving against the upgraded schema. In an embedded deployment, opening the database runs the migrator. Replicas receive schema changes through synchronization. The authorization model’s current property selects the rules used for checks and new grants.

The manifest and ledger follow [Duct's migration component](https://duct-framework.org/docs/#_sql_migrations) and [Ragtime's ordered migration model](https://github.com/weavejester/ragtime). The runner uses this project's transaction capability so one connection can commit or roll back both DDL and ledger entries. The migration tests and schema documentation use the official Turso JDBC driver and run against TursoDB.

| Entry point | How it uses the Clojure core |
|---|---|
| Embedded JVM library | Calls the core in-process with the official embedded Turso JDBC driver. Java and Kotlin can share the same implementation through a JVM facade. |
| Standalone server | Adapts REST requests to the same operations. All mutations require `Idempotency-Key`. The adapter supplies authenticated context. |
| Combined deployment | Keeps copies of one logical tenant DB in sync through Turso Cloud or `linear`. The initial design uses one commit authority per tenant and allows local checks against a synchronized snapshot. A caller requiring a just-committed revocation needs a sufficiently recent snapshot or a check at the commit authority. |
| Future Node.js library | Shares portable logic through ClojureScript, uses the Node Turso SDK for persistence, and verifies behavior against the same fixtures as the JVM implementation. |

The embedded library reads the active policy and relationships from one Turso snapshot, then evaluates the graph in Clojure. The dedicated grant API, REST server, and sync are later work. For table usage and column details, see the [generated tenant ERD](docs/db/README.md).

Core integration tests copy a closed, checkpointed Turso database with a fixed initial policy into a temporary directory per test. They exercise persistence across reopen, concurrent retries through one handle, tenant separation, and rollback on a database write failure. A recursive CTE test traverses parent links and subject sets using the stored relationship tuples.

## Contributor checks

Install the tools used by [CI](.github/workflows/check.yml). CI caches Maven dependencies by the dependency manifest, the pinned Souther compiler, and npm packages. The database docs use tbls 1.97.0. Run `npm ci --ignore-scripts` to install the pinned Standard Clojure Style formatter.

| Task | Purpose |
|---|---|
| `bb hooks` | Enable the repository's Git hooks. Pre-commit runs both linters, and pre-push runs `bb check`. |
| `bb format` | Apply Standard Clojure Style. |
| `bb lint` | Check clj-kondo diagnostics and Standard Clojure Style. |
| `bb model` | Compile Souther with adequacy checks and treat warnings as build errors. |
| `bb erd` | Apply the packaged migrations to a fresh Turso database and regenerate the [database docs](docs/db/README.md) with tbls. |
| `bb check` | Run model checks, Clojure tests, lint, and the database docs drift check. |

Commit the regenerated `docs/db` directory along with schema changes. It includes the ERD, table documentation, and schema JSON. After Turso checkpoints and closes the temporary DB, tbls reads its SQLite-compatible file in read-only mode. Table and column descriptions come from [tbls configuration](.tbls.yml). CI compares the whole generated directory with the submitted files and reports missing, changed, and unexpected paths.
