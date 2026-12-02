# Credric vocabulary

## Display names, identifiers, and references

| Term | Meaning | Example |
|---|---|---|
| Display name | Text for a person. It may contain spaces or punctuation, and multiple entities may share it. Changing it leaves the entity's identity intact. | `月次レポートの編集者` |
| Identifier (ID) | A value a machine uses for equality or lookup. State who assigns it and where it is unique. | Credric issues a monotonic ULID for a grant. |
| Qualified key | A key in the form `namespace/local-id` for a declaration in the authorization rules. The Souther primitive is `QualifiedId`. | `docs/editor` identifies a role, and `docs/report` identifies a resource type. |
| External ID | The opaque identifier an external authority assigns to an instance. Credric preserves its code points. | `42` |
| External reference | The authority and external ID together. A typed reference also carries the applicable resource or principal type ID. | `reports.example` + `42` identifies one report of type `docs/report`. OIDC uses issuer + subject. |
| Alias | An external reference recorded as an alternate identifier on an entity. An entity can have zero or more aliases. | A report can record both `legacy-reports.example` + `R-42` and `billing.example` + `AR-31`. |

Use `display_name` for human-readable text, `id` for a stored identity, `*_id` for a row reference, `*_key` for a declared key, and `*_ref` for an external reference. A property key used in lookup is a machine key. A namespace belongs to the declaration's identifier. An authority qualifies an external instance's identifier.

An alias belongs to the entity's properties. An alias filter may return multiple matches. The same external ID can appear in multiple entities' aliases. The core evaluates authorization on the entity's primary reference.

## Authorization rules

The SQL table `authorization_model` identifies an independently versioned set of authorization rules in a tenant. Its property record contains the relation declarations and permission expressions. The atom selects the active property. For example, the rules can declare that `docs/report` accepts a direct user on `docs/editor` and that editors can perform `docs/edit`. A relationship separately says that Aya is an editor of report 42.

**Authorization policy** is the set of rules stored in an authorization model property. A relationship property records the specific policy that admitted it when that information is available.

## Metadata

Metadata is a property of its target. An API can attach a label to a principal, resource, role, relationship, or tenant. The `system`, `user`, and `app` scopes identify who controls a value. The key identifies which property is set, and the value can be versioned or removed.

Metadata on a Credric-owned target belongs to its property snapshot. Register a resource or principal reference to attach metadata. The reference remains usable for authorization and relationship queries without registration. See [database design](database-design.md).
