# SOC-109 — Manual vouchers with types, series and maker-checker

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-109** · component **Treasury** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items FIN-08). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Ledger postings come only from code paths. Bank charges, interest received, petty cash and year-end entries need a manual path, and auditors expect voucher numbers (inferred). Add voucher_type and voucher_number to ledger transactions and a draft-then-approve voucher flow under the period rules. Follow-up of SOC-100.

## Preconditions (must already exist)
SOC-100 part 2, SOC-52 (attachments).
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.

## Data model and contract (from the comparison review)
Restored from review item FIN-08. Field and state names are the starting design; a change needs a reason in the review register.
- `ledger_transaction` gains `voucher_type` and `voucher_number`, with `UNIQUE (tenant_id, voucher_type, financial_year, voucher_number)`.
- `POST /api/v1/ledger/vouchers {type, date, lines[], narration, attachmentIds}` creates a `DRAFT`; `attachmentIds` are SOC-52 file ids.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/ledger/vouchers creates a DRAFT; POST /api/v1/ledger/vouchers/{id}/approve by a different user posts it
- voucher numbers are unique per (tenant, type, financial year)
- a voucher can never be deleted; it is corrected by a reversing voucher
- posting follows the SOC-100 part 2 period rules
- a voucher can carry attachmentIds from the private file service (SOC-52), checked to belong to the same society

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
