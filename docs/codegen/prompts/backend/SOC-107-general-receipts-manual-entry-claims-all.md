# SOC-107 — General receipts: manual entry, claims, allocation, advances, bounces

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-107** · component **Treasury** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items FIN-03). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Collection is designed only for virtual accounts. Many members will still pay by cheque, cash or bank transfer to the society account (inferred). Add one money-in model: receipt, receipt_allocation and a per-unit advance, a resident payment claim the treasurer accepts or rejects, and a bounce that reverses with a linked journal. SOC-103's webhook posts through the same path.

## Preconditions (must already exist)
SOC-100 part 2, SOC-101, SOC-19 (unit check on resident claims), SOC-52 (proof files).
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Contract: docs/api/billing.md. Journals: docs/api/billing-journals.md.
- Approved credit-note decision: excess credit from an already paid invoice belongs to its original liable payer. Apply it automatically to the same payer's next invoice, or refund via maker-checker. A later unit owner or tenant does not inherit the credit. Include this decision in the PR description.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.
- **DNC-11:** Never restrict essential services for defaulters (gate entry, visitor approval for the household, emergency features, notices, the member's own statements and dispute tools). Only discretionary amenities may be restricted, and only where a bylaw says so, with the bylaw reference recorded.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/billing/receipts (Idempotency-Key) records a receipt; without explicit allocations it pays the oldest dues first per society policy and puts any remainder in the unit's advance
- a Rs 1,200 receipt against Rs 1,000 dues posts Dr bank 1,200 / Cr receivable 1,000 / Cr advances 200 (docs/api/billing-journals.md)
- POST /api/v1/billing/receipts/{id}/bounce writes a reversal journal, re-opens the invoices and can raise a bounce-charge invoice
- POST /api/v1/me/units/{unitId}/payment-claims and POST /api/v1/billing/payment-claims/{id}/decision work; an accepted claim creates exactly one receipt
- allocation locks receipt and invoices in a stable order; concurrent allocation never over-allocates
- credit-note excess for an already paid invoice is applied only to subsequent invoices of that same liable payer or refunded through maker-checker; a change of payer leaves the credit with its original payer
- a CASH receipt debits 1100 Cash in hand; an unused advance is refunded by POST /api/v1/billing/units/{unitId}/advance-refunds after a different checker approves (Dr advances / Cr bank)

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
