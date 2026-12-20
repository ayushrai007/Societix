# SOC-110 — Statutory report pack and fiscal-year statements

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-110** · component **Treasury** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items FIN-09, RPT-05). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Only trial balance, P&L and balance sheet exist. Add, in order: member statement of account, general ledger with running balance, cash and bank book, receivables ageing, receipt and bill registers, TDS payable by section and PAN, GST output and input summary, and day book. Rename the user-facing P&L to Income & Expenditure (keep the path), add a fiscal-year trial balance with opening and closing per account, and comparative columns. Follow-up of SOC-105.

## Preconditions (must already exist)
SOC-105, SOC-100 part 2, SOC-25.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- The TDS report needs vendor PAN from SOC-112.

## Do-not-copy rules
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- each listed report is available, read-only and tenant-scoped, with roles recorded in docs/api/reports.md
- GET /api/v1/ledger/trial-balance?financialYear=2026-27 returns openingBalanceMinor and closingBalanceMinor per account with balanced and asOf
- balance sheet and income & expenditure show previous-year comparatives
- large ranges run as asynchronous report runs (SOC-25)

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
