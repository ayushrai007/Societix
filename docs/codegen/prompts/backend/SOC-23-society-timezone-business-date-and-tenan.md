# SOC-23 — Society timezone, business date and tenant job-run ledger

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-23** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Highest**.
Added by the NoBrokerHood comparison review (items PLT-07). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
The daily job runs at 02:00 in a zone that defaults to UTC, society has no timezone, and recurring jobs have no per-tenant deduplication. Add society.timezone (default Asia/Kolkata), a BusinessCalendar with today(tenant) and holidays, and job_run(tenant_id, job_kind, occurrence_key, ...) that every recurring job claims first. SOC-101/104 due dates and SLA timers depend on it. Follow-up of SOC-22.

## Preconditions (must already exist)
SOC-10, SOC-22.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Data model and contract (from the comparison review)
Restored from review item PLT-07. Field and state names are the starting design; a change needs a reason in the review register.
- `society` adds `timezone TEXT NOT NULL DEFAULT 'Asia/Kolkata'`, paired with `BusinessCalendar.today(tenant)` and society holidays.
- `job_run(tenant_id, job_kind, occurrence_key, status, attempt, lease_until, started_at, finished_at, error_code, UNIQUE(tenant_id, job_kind, occurrence_key))`. Every recurring job claims its occurrence here first.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- society has a NOT NULL IANA timezone defaulting to Asia/Kolkata
- BusinessCalendar.today(tenant) returns the society-local date and is used for due-date computation
- job_run has UNIQUE (tenant_id, job_kind, occurrence_key) with lease, attempt and terminal status; a retried or concurrent run claims an occurrence once
- docs state that dates are society-local LocalDate and instants are UTC, and SOC-22.md and the archive agree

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
