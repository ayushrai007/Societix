# SOC-126 — Vehicle register

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-126** · component **Gate** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items PRK-01). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
SOC-124 (recognise a known plate) and SOC-201 (import residents and vehicles) both assume a vehicle table that does not exist. Add vehicle per unit with a normalised registration number unique while active, vehicle_tag (RFID, FASTag, sticker) with issue and return dates, and resident and committee endpoints. Registration numbers are personal data: mask them in guard and visitor lists, and keep visitor vehicle numbers under the 30-day rule.

## Preconditions (must already exist)
SOC-14.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET/POST /api/v1/units/{id}/vehicles, GET /api/v1/me/vehicles and DELETE (soft retire) work and are tenant-isolated
- an active registration number is unique per society after normalisation
- guard and visitor lists show masked registration numbers
- SOC-124 and SOC-201 can match and import against this table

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
