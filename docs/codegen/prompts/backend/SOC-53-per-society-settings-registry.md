# SOC-53 — Per-society settings registry

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-53** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-06). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
All configuration is global; billing cadence, gate retention, quiet hours and amenity rules need per-society values. Add society_setting with a typed registry in code (key, schema, default, allowed range, role allowed to change), audited changes and versions pinned by dependent records.

## Preconditions (must already exist)
SOC-40.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Keep the registry small and opinionated. SOC-120–122 owns visitor retention in `gate_policy.retention_days`; SOC-33 owns notification quiet hours in `society.quiet_hours_start` and `quiet_hours_end`. Keep one authoritative policy for each. The shared registry supplies the monthly billing configuration and amenity defaults.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-09:** Opinionated defaults with a small, versioned settings registry: at most three escalation levels, about ten amenity policy fields, fixed roles plus the two named personas; no free-form ACL editor.
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Data model and contract (from the comparison review)
Restored from review item PLT-06. Field and state names are the starting design; a change needs a reason in the review register.
- `society_setting(tenant_id, key, value jsonb, version, updated_by, updated_at)` backed by a typed registry in code (key, schema, default, allowed range, and role allowed to change it).
- Every change writes an audit row (`society.setting.changed`) and increments `version`; dependent records pin `version`.
- API: `GET /api/v1/society/settings` and `PUT /api/v1/society/settings/{key} {value, expectedVersion}`.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET /api/v1/society/settings and PUT /api/v1/society/settings/{key} {value, expectedVersion} work and are tenant-isolated
- a value outside the registry's schema or range is rejected with 400 SOC-400-VALIDATION
- every change writes an audit entry and increments the version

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
