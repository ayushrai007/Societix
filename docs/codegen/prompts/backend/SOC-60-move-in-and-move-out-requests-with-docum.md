# SOC-60 — Move-in and move-out requests with document checklists

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-60** · component **Platform** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items RES-05). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
A move is implicit today: membership approval creates occupancy and vacating ends it, with no request, documents, dues check or date. Tenant turnover is the main source of resident churn (inferred). Add versioned move requirements by movement and audience, and move requests that pass document verification, a dues-clearance step and scheduling before completion atomically starts or ends occupancy. Completion can create a material gate pass and book the service lift once those exist.

## Preconditions (must already exist)
SOC-17, SOC-52, SOC-107.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Statuses: SUBMITTED, DOCS_VERIFIED, DUES_CLEARED, SCHEDULED, COMPLETED, CANCELLED, REJECTED.
- GATE-08 material passes and AMN-03 lift booking are later links, not preconditions.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-02:** Collect no health, quarantine or similar household data; pets, vehicles and emergency contacts only with a stated purpose and revocation.
- **DNC-11:** Never restrict essential services for defaulters (gate entry, visitor approval for the household, emergency features, notices, the member's own statements and dispute tools). Only discretionary amenities may be restricted, and only where a bylaw says so, with the bylaw reference recorded.

## Data model and contract (from the comparison review)
Restored from review item RES-05. Field and state names are the starting design; a change needs a reason in the review register.
- `move_requirement(tenant_id, id, version, movement ∈ {MOVE_IN, MOVE_OUT}, applies_to ∈ {OWNER, TENANT}, title, accepted_media_types, mandatory)`.
- `move_request(tenant_id, id, unit_id, membership_id, movement, effective_on, requirement_version, status ∈ {SUBMITTED, DOCS_VERIFIED, DUES_CLEARED, SCHEDULED, COMPLETED, CANCELLED, REJECTED}, version)`.
- Completion starts or ends `unit_occupancy` atomically (SOC-17).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET /api/v1/move-requirements?movement&appliesTo lists the current requirement version
- POST /api/v1/move-requests, POST /api/v1/move-requests/{id}/decision (expectedVersion) and POST /api/v1/move-requests/{id}/complete work and are tenant-isolated
- a move-out cannot complete while the unit has uncleared dues unless a committee member records an override with a reason
- completion starts or ends occupancy in the same transaction; a cancelled move leaves access unchanged
- move documents are stored through the private file service, never in lists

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
