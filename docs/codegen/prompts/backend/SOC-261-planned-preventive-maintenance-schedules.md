# SOC-261 — Planned preventive maintenance schedules

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-261** · component **Assets** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items INV-03). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Prove to the AGM and to insurers that lifts and fire systems were serviced. Add maintenance schedules (recurrence rule, timezone, checklist, assignee, reminders, version) that generate one task per occurrence through the scheduled-job framework with job_run deduplication, and completion with checklist results.

## Preconditions (must already exist)
SOC-260, SOC-23.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- re-running the scheduler creates no second task for the same (schedule, due date)
- each task freezes its assignee and schedule version
- POST /api/v1/maintenance-tasks/{id}/complete records checklist results and the actor; a failed item can raise a helpdesk ticket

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
