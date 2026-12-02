# Credric

Credric is an embeddable relationship-based authorization library for multi-tenant applications. Each tenant has its own logical Turso database. Applications define their own resource types, principal types, roles, and permissions.

## Try the prototype

Run `clojure -M:test` with Clojure CLI and a JVM. The runnable prototype opens a separate in-memory store for each tenant and covers relationship writes, permission checks, and relationship history.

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
- Parse external data into domain values before evaluating policy. The pure `.cljc` code takes model state, relationships, and parsed commands. The application layer supplies storage, time, and ID generation. `model/identity.souther` sketches the initial Souther primitives. The prototype currently uses Clojure parsers, and the Souther decoder integration remains to be wired.
- Writes use immutable versions and tombstones. A successful change advances the current-state pointer and its generation. The transaction records the actor and optional API client. A matching replay returns the recorded outcome, even after later changes. An already-satisfied write creates no version. The in-memory adapter commits the state and receipt together with CAS.
- API failures use Cognitect Anomalies categories and qualified error codes. A successful permission check can return `{:allowed false}`.

## Persistence and deployment

`resources/schema.sql` is the proposed physical schema for one tenant DB. It includes separate rows for current state, versions, transactions, and idempotency receipts. Metadata is scoped to `system`, `user`, or `app` and attaches to a stable target key. It can label an external reference before that reference appears in any relationship. Read APIs can filter by qualified label key and owner scope.

| Planned entry point | How it uses the Clojure core |
|---|---|
| Embedded JVM library | Calls the core in-process with a local Turso adapter using `coffi`. Java and Kotlin can share the same implementation through a JVM facade. |
| Standalone server | Adapts REST requests to the same operations. All mutations require `Idempotency-Key`. The adapter supplies authenticated context. |
| Combined deployment | Keeps copies of one logical tenant DB in sync through Turso Cloud or `linear`. The initial design uses one commit authority per tenant and allows local checks against a synchronized snapshot. A caller requiring a just-committed revocation needs a sufficiently recent snapshot or a check at the commit authority. |
| Future Node.js library | Shares portable logic through ClojureScript, uses the Node Turso SDK for persistence, and verifies behavior against the same fixtures as the JVM implementation. |

The native Turso adapter, Souther-generated decoder, persistent metadata, model activation, REST server, and sync are implementation work beyond this prototype. The native adapter needs an integration test for atomic receipt, history, and generation updates. The graph evaluator currently reads the in-memory snapshot. The planned persistent path uses recursive CTEs for traversals where the model permits them.
