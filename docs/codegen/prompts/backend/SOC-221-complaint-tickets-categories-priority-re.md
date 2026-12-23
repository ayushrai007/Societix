# SOC-221 — Complaint tickets: categories, priority, reference, unit, reopen

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-221** · component **Helpdesk** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items HD-02, HD-06). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
The PR #39 ticket has no unit or location, priority, subcategory, reference, attachments, due times or reopen path; its category is a CHECK enum and its foreign keys omit tenant_id. Add ticket_category, a society-scoped reference, unit or location, priority, visibility, due timestamps, version and a reopen event; use composite tenant keys and stored-file attachments. Publish docs/api/helpdesk.md with the state diagram.

## Preconditions (must already exist)
SOC-220, SOC-19, SOC-52.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- HD-04 visit slots and canned replies and HD-05 work permits are parked 'could' items.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-13:** The assistant never raises a ticket on its own. It proposes a draft that the user confirms, and the conversation stays in its own access-controlled store.

## Data model and contract (from the comparison review)
Restored from review item HD-02. Field and state names are the starting design; a change needs a reason in the review register.
- `ticket_category(tenant_id, id, parent_id NULL, name, active)` replaces the CHECK enum.
- `ticket` adds `reference` (society sequence such as `T-2026-000123`, `UNIQUE (tenant_id, reference)`), `unit_id NULL`, `location_label NULL`, `priority ∈ {LOW, MEDIUM, HIGH, URGENT}`, `category_id`, `subcategory_id`, `first_response_due_at`, `resolution_due_at`, `first_responded_at`, `sla_rule_version`, `visibility ∈ {PRIVATE, COMMUNITY}`, `version`, and composite tenant FKs `(tenant_id, raised_by_membership_id)` and `(tenant_id, unit_id)`.
- The reporter may reopen a `CLOSED` ticket within N days (a society setting, SOC-53); reopening is a new event and keeps the history.

## Open questions (decide before building; do not guess)
- The due time comes from SOC-222's SLA policy, which comes later. Until SOC-222 ships, a ticket shows no due time.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a resident raises a ticket for their unit or a common area and sees its reference (and its due time once SOC-222 ships)
- categories are rows, not a CHECK enum; foreign keys include tenant_id
- POST /api/v1/tickets/{id}/comments, /transitions {target, reason, expectedVersion} and /reopen work; reopening keeps the history
- docs/api/helpdesk.md shows OPEN -> ASSIGNED -> IN_PROGRESS <-> PAUSED -> RESOLVED -> CLOSED -> REOPENED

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
