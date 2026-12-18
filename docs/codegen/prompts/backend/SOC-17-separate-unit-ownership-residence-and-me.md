# SOC-17 — Separate unit ownership, residence and membership

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-17** · component **Platform** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Highest**.
Added by the NoBrokerHood comparison review (items RES-03). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
unit_occupancy allows one active occupancy per membership, conflates owning and living, and vacating a unit suspends its owners. Add dated unit_ownership with shares, widen occupancy relationships (OWNER_RESIDENT, TENANT, FAMILY, CARETAKER), key active occupancy by (tenant, unit, membership), and make vacating end residence only. SOC-101 billing, SOC-161/162 voting and SOC-19 authorization depend on it. Follow-up of SOC-14.

## Preconditions (must already exist)
SOC-14.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- A deferred constraint trigger enforces the share sum (an exclusion constraint cannot sum values); the service also checks it.
- A canceled move leaves access unchanged; a completed move revokes only the relationships that expire.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-16:** Breadth follows the shared records: household and units, then periods and books, then billing and receipts, then gate on units, then notices. Voting and AI follow once the electorate and invoices exist.

## Data model and contract (from the comparison review)
Restored from review item RES-03. Field and state names are the starting design; a change needs a reason in the review register.
- `unit_ownership(tenant_id, id, unit_id, membership_id, share_bps CHECK (share_bps BETWEEN 1 AND 10000), valid_during daterange, transfer_ref)` with active shares summing to at most 10000 via a deferred constraint trigger plus service check.
- `unit_occupancy.relationship` widens to `('OWNER_RESIDENT','TENANT','FAMILY','CARETAKER')`; active occupancy unique index moves from `(membership_id)` to `(tenant_id, unit_id, membership_id) WHERE ended_at IS NULL`; `started_at` and `ended_at` move to `DATE`.
- API: `GET /api/v1/units/{id}/owners`, `GET /api/v1/units/{id}/residents`, `POST /api/v1/units/{id}/household-members` (creates a pending `FAMILY` membership).

## Open questions (decide before building; do not guess)
- How existing OWNER occupancy rows become unit_ownership rows, and what share each gets when a unit has several owners.
- Correction: an exclusion constraint cannot enforce a sum of shares in PostgreSQL. Use a deferred constraint trigger plus the service check.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- an owner can hold two units in one society; a unit can have co-owners whose active shares sum to at most 10000 basis points
- vacating a unit ends residence only; ownership and membership remain, and a tenant is suspended only when no other active relationship exists
- GET /api/v1/units/{id}/owners, GET /api/v1/units/{id}/residents and POST /api/v1/units/{id}/household-members (pending FAMILY membership) work and are tenant-isolated
- move dates are calendar dates (DATE), and existing occupancy rows are migrated without loss
- docs/api/units.md and docs/tasks/SOC-14.md describe the new model

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read or write society B.
- MANDATORY idempotency test for every create or command that can be retried: a repeated call causes no duplicate effect.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
