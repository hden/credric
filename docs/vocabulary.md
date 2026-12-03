# Credric vocabulary

Use Zanzibar for the relationship graph, SpiceDB for the distinction between a stored relation and a computed permission, and OIDC for end-user identity. Looker is a reference for the user-facing idea of assigning roles to users and groups. A Looker role pairs a permission set with a model set. Credric applications define how their role assignments contribute to permissions.

- [Zanzibar paper, sections 2.1 and 2.3](https://www.usenix.org/system/files/atc19-pang.pdf)
- [SpiceDB schema language](https://authzed.com/docs/spicedb/concepts/schema)
- [OIDC Core, claim stability and uniqueness](https://openid.net/specs/openid-connect-core-1_0.html#ClaimStability)
- [Looker access control, roles](https://docs.cloud.google.com/looker/docs/access-control-and-permission-management#roles)

## Authorization

| Term | Meaning | Example |
|---|---|---|
| Object | A node in the authorization graph. A resource is an object on which an application checks an action. A group is an object that can provide a subject set. | A document, its parent folder, or the finance group |
| Principal | An identity evaluated in a check or used as a direct subject. | A user or service account |
| Subject | A direct reference or a subject set. A subject set refers to an object and one of its relations. | Aya, or `finance#member` |
| Relation | A named link declared for an object kind. Its declaration constrains the permitted subjects. | `docs/parent`, `docs/member`, or `docs/editor` |
| Relationship | One stored fact of the form `object#relation@subject`. | `report-42#parent@monthly` |
| Role | An assignable relation used to express a responsibility on a resource. | `docs/editor` |
| Grant | A relationship that assigns a role on a resource to its subject. | `monthly#editor@finance#member` |
| Permission | An action checked against a resource. Its rule derives eligibility from relationships. | `docs/edit`, derived from editors on the folder |
| Authorization model | The declarations that give the graph meaning, including object kinds, relations, and permission rules. | A rule that lets a report inherit edit access through `docs/parent` |

Parent links and group memberships are relationships. Applications declare which links a permission follows. A namespace qualifies keys such as the relation `docs/editor` or the metadata key `billing/cost-center`. An object kind, such as `docs/report`, classifies graph nodes. A tenant selects a database. Each has a distinct purpose.

## Identity and references

| Term | Meaning |
|---|---|
| Display name | Human-readable text that can change independently of identity. |
| ID | A machine-assigned identity. New Credric records use monotonic ULIDs. |
| Qualified key | A declaration key in the form `namespace/local-key`. The Souther primitive for it is `QualifiedId`. |
| External reference | An authority and its opaque external ID, qualified by an object kind when used in the graph. OIDC end-user identity uses the verified issuer and subject together. |
| Weak reference | An external reference usable in relationship writes and queries without a local registration. The external system determines existence and the guarantees of its IDs. |
| Alias | An alternate external reference recorded as a property. A filter can return multiple matches for the same alias. |

Use `display_name` for display text, `id` for stored identity, `*_id` for a row reference, `*_key` for a declared key, and `*_ref` for an external reference.

## Metadata registration

Registration explicitly makes a weak reference addressable for metadata. A registered reference remains a weak reference. Metadata values belong to their target and have a `system`, `user`, or `app` scope. Database-level metadata belongs to the tenant database. The physical schema shares storage for these two attachment cases. See [database design](database-design.md).


## Time

`history` shows changes and their transactions. An `as-of` query would evaluate a past snapshot. A `since` query would read changes after a boundary. See [Datomic database filters](https://docs.datomic.com/reference/filters.html).
