# SOC-204 — Society data export package

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-204** · component **Migration** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-18). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
M6 covers import only. Offer an exit path: POST /api/v1/exports/society runs a report job producing a ZIP with a manifest, versioned CSVs per entity with stable ids, a Tally-importable ledger, files with SHA-256 and a reconciliation summary. It needs Secretary and Treasurer approval and the package stays available for 24 hours; each download is a 5-minute grant. A trust signal for committees that switch provider. The DPDP Act 2023 has no data-portability right, so this is a product choice (confirm with counsel).

## Preconditions (must already exist)
SOC-25, SOC-114.
If a precondition is missing, **stop and tell me** instead of building around it.

## Do-not-copy rules
- **DNC-07:** No tenant data on third-party surfaces: dashboards come from Societix's own API, and reports are delivered only as links to role-checked downloads, never as attachments to arbitrary addresses.

## Open questions (decide before building; do not guess)
- Full-package restore into a new tenant (beyond importing the Tally-importable ledger via SOC-200) needs an importer for the package's entity CSVs in a follow-up ticket.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- the export needs Secretary and Treasurer approval before it runs
- the package contains a manifest, versioned CSV headers, stable ids, file checksums and a reconciliation summary
- importing the package's Tally-importable ledger into a new tenant via SOC-200 reproduces the balances (full-package restore awaits its own importer)
- the package expires after 24 hours, each download is a 5-minute grant, and every download is logged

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
