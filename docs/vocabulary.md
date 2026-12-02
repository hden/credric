# Credric vocabulary

## Display names, identifiers, and references

| Term | Meaning | Example |
|---|---|---|
| Display name | Text for a person. It may contain spaces or punctuation, and multiple entities may share it. Changing it leaves the entity's identity intact. | `月次レポートの編集者` |
| Identifier (ID) | A value a machine uses for equality or lookup. State who assigns it and where it is unique. | Credric issues a monotonic ULID for a grant. |
| Qualified ID | An identifier in the form `namespace/local-id` for a declaration in the authorization rules. | `docs/editor` identifies a role, and `docs/report` identifies a resource type. |
| External ID | The opaque identifier an external authority assigns to an instance. Credric preserves its code points. | `42` |
| External reference | The authority and external ID together. A typed reference also carries the applicable resource or principal type ID. | `reports.example` + `42` identifies one report of type `docs/report`. OIDC uses issuer + subject. |
| Alias | An external reference recorded as an alternate identifier on an entity. An entity can have zero or more aliases. | A report can record both `legacy-reports.example` + `R-42` and `billing.example` + `AR-31`. |

Use `display_name` for human-readable text, `id` or `*_id` for identity, and `*_ref` for a reference. A property key used in lookup is a machine key. A namespace belongs to the declaration's identifier. An authority qualifies an external instance's identifier.

An alias belongs to the entity's properties. For an optional lookup API, the lookup scope would need to resolve each active alias to one entity. The core evaluates authorization on the entity's primary reference. Datomic's [unique identities and lookup refs](https://docs.datomic.com/schema/identity.html) are the design reference.

## Authorization rules

The SQL table currently called `data_model` identifies an independently versioned set of authorization rules in a tenant. Its property record contains the relation declarations and permission expressions. The atom selects the active property. For example, the rules can declare that `docs/report` accepts a direct user on `docs/editor` and that editors can perform `docs/edit`. A relationship separately says that Aya is an editor of report 42.

**Authorization policy** describes that concept. `policy` is a candidate physical name. A tenant can use model revisions to publish new rules and test their compatibility with existing relationships.

## Metadata

Metadata is a property of its target. An API can attach a label to a principal, resource, role, relationship, or tenant. The `system`, `user`, and `app` scopes identify who controls a value. The key identifies which property is set, and the value can be versioned or removed.

For a Credric-owned record the natural attachment point is its property state. For an external target, a tenant can keep annotations in a local sidecar keyed by the external reference. The sidecar is subordinate to the target, and the reference remains usable without a local annotation. The current `metadata` and `metadata_property` tables are a draft implementation. A physical redesign needs to choose how owner-scoped updates and label searches share history.
