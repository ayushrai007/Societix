# SOC-55 — Committee dashboard summary

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-55** · component **Platform** · suggested sprint **Backlog** ·
size **2 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items RPT-03). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
The committee needs one landing summary with an as-of time. Add GET /api/v1/dashboard/summary returning role-filtered counts (pending approvals by kind, open tickets by priority, dues collected this month, arrears, visitors inside now), each with asOf.

## Preconditions (must already exist)
SOC-19, SOC-114.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Counts for modules not yet built are omitted rather than faked.

## Do-not-copy rules
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET /api/v1/dashboard/summary returns only the counts the caller's roles may see
- every figure carries an asOf timestamp
- the summary is computed from Societix's own data, with no third-party analytics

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
