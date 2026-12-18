# SOC-25 — Asynchronous report runs with expiring downloads

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-25** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items RPT-01). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Reports are synchronous today and large ledgers will time out; exports are the main path for personal data to leave. Add report_run with immutable parameters and as-of time, POST /api/v1/report-runs (202, Idempotency-Key), status, and a download that rechecks roles and returns a 5-minute grant. Neutralise spreadsheet formulas and stamp every export with society, as-of time and requester.

## Preconditions (must already exist)
SOC-23, SOC-52, SOC-144.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Report types and their roles come from docs/api/reports.md.

## Do-not-copy rules
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.

## Data model and contract (from the comparison review)
Restored from review item RPT-01. Field and state names are the starting design; a change needs a reason in the review register.
- `report_run(tenant_id, id, report_type, parameters jsonb, as_of, requested_by, status ∈ {QUEUED, RUNNING, READY, FAILED, EXPIRED}, attempt, file_id NULL, file_sha256, expires_at, error_code)`.
- The download grant is 5 minutes (SOC-52); a `READY` run becomes `EXPIRED` when its file is purged.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/report-runs returns 202 with a status link; repeating with the same Idempotency-Key returns the same run
- GET /api/v1/report-runs/{id}/download rechecks the caller's role and returns a short-lived grant; every download is logged
- CSV cells starting with =, +, - or @ are prefixed so spreadsheets do not evaluate them
- every export carries a header row with society name, as-of time and requester; expired files are purged

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY idempotency test for every create or command that can be retried: a repeated call causes no duplicate effect.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
