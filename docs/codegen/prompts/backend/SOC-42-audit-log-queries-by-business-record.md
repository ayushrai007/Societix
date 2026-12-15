# SOC-42 — Audit-log queries by business record

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-42** · component **Platform** · suggested sprint **Backlog** ·
size **2 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items FIN-20). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
GET /api/v1/audit-log only pages by position; an auditor cannot ask who changed one bill. Add indexed resourceType, resourceId, actorMembershipId, from and to filters. Bill history (joining audit and ledger reversals) follows with SOC-101. Follow-up of SOC-40.

## Preconditions (must already exist)
SOC-40.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET /api/v1/audit-log accepts resourceType, resourceId, actorMembershipId, from and to, all indexed
- filters never widen the caller's tenant scope and keep the existing page limit
- docs/api/audit-log.md documents the filters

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
