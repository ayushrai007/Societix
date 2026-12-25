# SOC-42 — Audit-log queries by business record

Merge state: **Open**, not merged. Owner: Ayush. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-50 (#50); migration V32.

## What was built

- **V32** adds `resource_type`, `resource_id` and `actor_membership_id` to `audit_log`, with an index
  for each filter. The ledger, payout and bank-revision triggers now name their record (a payout's
  revoked and repeated approvals name the payout, though their operation IDs are derived). The append
  trigger sets the actor from `app.actor_identity_id`: the approved membership of that identity in the
  entry's society, never a value from the insert. Existing entries get their record filled in; their
  actor stays unknown. The back-fill lifts forced RLS and the append-only trigger for the migration's
  transaction only (`AuditFilterMigrationIT`, as a non-superuser deployer).
- **Request actor.** `MembershipAuthorizationFilter` binds the verified `userId` with the society, and
  `RequestTenantTransactionListener` sets `app.actor_identity_id` in the same statement as
  `app.tenant_id`.
- **API.** `GET /api/v1/audit-log` takes `resourceType`, `resourceId`, `actorMembershipId`, `from` and
  `to`; entries return the three new fields.
- New entries hash the three fields too (`hash_version` 2), so verification catches a changed actor or
  record; entries from before V32 keep their version 1 hash.

## Acceptance criteria

| Criterion | Test |
|---|---|
| `GET /api/v1/audit-log` accepts `resourceType`, `resourceId`, `actorMembershipId`, `from` and `to`, all indexed | `AuditLogFiltersIT.auditorFiltersByRecordActorAndTimeAndPagesWithinTheFilter`; `entriesNameTheirRecordAndTheActingMembershipOfTheRequest`; `everyFilterHasAnIndex` (index names, and the plan uses the resource index) |
| Filters never widen the caller's tenant scope and keep the existing page limit | `filtersNeverWidenTheSocietyAndAreValidated` (another society's record and actor give nothing; bad type, empty window, bad instant and a limit of 101 give `400`); the paging part of the filter test |
| docs/api/audit-log.md documents the filters | audit-log.md, "Filter entries" |

## Notes

- Bill history (audit entries joined with ledger reversals) comes with SOC-101.
- Entries written by background work have no actor.
