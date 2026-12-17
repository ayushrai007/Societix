# SOC-115 — Purchase requests, quotations and purchase orders

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-115** · component **Treasury** · suggested sprint **Backlog** ·
size **8 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items VEN-04). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
SOC-183 promises AI tender comparison but no quotation record exists, and capex from the sinking fund needs documented competitive quotes (inferred). Add purchase requests with lines, quotations per vendor, and purchase orders with HSN/SAC and GST lines, approved through SOC-114. Write docs/api/procurement.md with the state diagram before building. Estimated XL: split before starting.

## Preconditions (must already exist)
SOC-112, SOC-114, SOC-52.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-14:** One vendor master with roles; never a second, unrelated vendor list.

## Data model and contract (from the comparison review)
Restored from review item VEN-04. Field and state names are the starting design; a change needs a reason in the review register.
- `purchase_request(tenant_id, id, number, title, kind ∈ {SERVICE, GOODS, ASSET}, priority, needed_by, estimated_minor, status, revision, version)` and `purchase_request_line(description, qty NUMERIC(12,3), uom, est_rate_minor)`.
- `quotation(tenant_id, id, request_id, vendor_id, amount_minor, gst_minor, valid_until, payment_terms, document_id, status ∈ {RECEIVED, SHORTLISTED, SELECTED, REJECTED})`.
- `purchase_order(tenant_id, id, number, vendor_id, request_id NULL, quotation_id NULL, order_date, status, revision)` and `purchase_order_line(hsn_sac, qty, rate_minor, discount_minor, cgst_minor, sgst_minor, igst_minor)`.
- Approvals go through SOC-114.

## Open questions (decide before building; do not guess)
- "A receipt cannot exceed the remaining ordered quantity" needs a goods receipt record, which is not designed yet (for example goods_receipt and goods_receipt_line against purchase-order lines).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- purchase_request, quotation and purchase_order (with lines) exist with revisions; approvers and commercial terms freeze at submission
- a rejected request returns to draft as a new revision; cancellation is guarded
- a receipt cannot exceed the remaining ordered quantity without a separate approval
- SOC-183 can read structured quotation rows for a request
- docs/api/procurement.md holds the state diagram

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
