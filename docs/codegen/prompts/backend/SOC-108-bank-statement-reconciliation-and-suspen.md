# SOC-108 — Bank-statement reconciliation and suspense account

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-108** · component **Treasury** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items FIN-04). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Contract:** [`docs/api/billing.md`](../../../api/billing.md) (bank statements and suspense) and
[`billing-journals.md`](../../../api/billing-journals.md) (journals 16 and 17).

## Goal
SOC-103 promises an unmatched queue without a contract, and there is no bank-statement import. Auditors ask for a bank reconciliation statement (inferred). Add statement imports and lines, reconciliation matches and an UNMATCHED_RECEIPTS suspense liability, with an allocation path from suspense to a unit.

## Preconditions (must already exist)
SOC-107, SOC-52.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.

## Data model and contract (from the comparison review)
Restored from review item FIN-04. Field and state names are the starting design; a change needs a reason in the review register.
- `bank_statement_import(tenant_id, id, bank_account_id, file_id, period, status)`.
- `bank_statement_line(tenant_id, id, import_id, value_on, amount_minor, direction, reference, narration_hash, UNIQUE(tenant_id, bank_account_id, value_on, amount_minor, reference))` (join or store `bank_account_id` for the unique key).
- `reconciliation_match(tenant_id, statement_line_id, ledger_transaction_id, matched_by, matched_at)`.
- Add an `UNMATCHED_RECEIPTS` suspense liability account (`2350` in [`billing-journals.md`](../../../api/billing-journals.md)) in the seed chart.
- API: `POST /api/v1/bank-statements` (upload -> `202` job), `GET /api/v1/bank-statements/{id}/lines?status=UNMATCHED`, `POST /api/v1/reconciliation-matches`, `POST /api/v1/billing/suspense/{lineId}/allocate {unitId}`.

## Open questions (decide before building; do not guess)
- The bank statement file format (CSV columns, or a bank-specific format) for the first bank.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/bank-statements uploads a statement and returns 202; re-importing the same lines creates no duplicates
- GET /api/v1/bank-statements/{id}/lines?status=UNMATCHED and POST /api/v1/reconciliation-matches work
- money with no match sits in the suspense account and POST /api/v1/billing/suspense/{lineId}/allocate moves it to a unit
- a bank reconciliation statement for a period can be produced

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
