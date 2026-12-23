# SOC-113 — Vendor bills and payment against bills

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-113** · component **Treasury** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items VEN-02). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
A payout is a standalone amount with no underlying bill, partial payment or advance. Add vendor_bill (unique per vendor invoice number) whose approval posts expense, input tax, TDS payable and vendor payable, and payout_allocation so payouts settle bills.

## Preconditions (must already exist)
SOC-112.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.

## Data model and contract (from the comparison review)
Restored from review item VEN-02. Field and state names are the starting design; a change needs a reason in the review register.
- `vendor_bill(tenant_id, id, vendor_id, vendor_invoice_no, bill_date, due_on, po_id NULL, gross_minor, gst_input_minor, tds_section, tds_minor, status ∈ {DRAFT, APPROVED, PART_PAID, PAID, CANCELLED}, txn_id)` with `UNIQUE (tenant_id, vendor_id, vendor_invoice_no)`.
- `po_id` links a bill to a SOC-115 purchase order when one exists.
- Ageing: `GET /api/v1/ledger/reports/vendor-ageing` (listed in docs/api/reports.md).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/vendor-bills and POST /api/v1/vendor-bills/{id}/approve work; a duplicate vendor invoice number is rejected
- approval posts a balanced accrual journal; a payout against bills debits vendor payable and credits bank
- GET /api/v1/vendors/{id}/outstanding and the vendor ageing report work
- docs/api/payouts.md shows payouts referencing bills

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
