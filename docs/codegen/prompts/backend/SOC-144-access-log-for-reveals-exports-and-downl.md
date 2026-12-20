# SOC-144 — Access log for reveals, exports and downloads

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-144** · component **Privacy** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-14). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Design:** read [M5 privacy design](../../../delivery/tasks/M5-privacy-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
The audit log records mutations only, yet GET /api/v1/memberships returns every verified phone in clear. Add an append-only access_log (phone reveal, export, download, copilot query, directory search, read of retained import data) separate from the mutation chain, optionally checkpointed daily into audit_log, and an auditor read endpoint.

## Preconditions (must already exist)
SOC-40.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- phone reveals, exports, downloads, copilot queries and directory searches each write one access_log row with purpose and trace id
- access_log rejects UPDATE and DELETE
- GET /api/v1/access-log?cursor is readable by AUDITOR only
- a daily checkpoint hash is written to the audit chain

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
