# SOC-103 — Zero-touch payment matching (PAIR TASK)

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-103** · component **Treasury** · suggested sprint **S4** ·
size **5 point(s)** · priority **Highest**.

## Goal
The headline feature. When the payment provider sends a 'money received' webhook, match it to the flat by its VAN/VPA, mark the invoice paid, and post it to the ledger - all automatically, no manual matching. Build this as a PAIR (Dev A + Dev B); it's the trickiest money path. Must be idempotent (a repeated webhook doesn't double-post).

## Preconditions (must already exist)
SOC-101, SOC-102, SOC-20.
Also required after the 2026-12 review: SOC-107 (receipt model). SOC-108 for the suspense list if it has merged; otherwise keep the suspense account and list minimal.
If a precondition is missing, **stop and tell me** instead of building around it.

> **Accounting periods (SOC-100 part 2):** ledger postings need an accounting period that accepts
> them. Once SOC-100 part 2A has merged, resolve it through SOC-100's shared period method rather
> than querying `accounting_period` directly. This is an automated posting, so follow rule R7.5 in
> [`SOC-100-accounting-periods.md`](../../../delivery/tasks/SOC-100-accounting-periods.md): if the
> event's date is in a period that is not `OPEN`, post on the processing date in the current `OPEN`
> period instead of failing. Production postings need SOC-100 part 2A; until it merges, tests insert
> periods as fixtures, as SOC-106 does.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: FIN-03, FIN-04, FIN-13, FIN-15.

- Post receipts with Cr receivable, never Cr income (docs/api/billing-journals.md; resolves an archive contradiction).
- Payment-gateway reconciliation stays separate from gate availability.

### Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.

## Open questions (decide before building; do not guess)
- Webhook money that matches no unit has no list endpoint, and POST /api/v1/billing/suspense/{lineId}/allocate fits only bank-statement lines.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a settlement webhook marks the right invoice paid and posts to the ledger
- a duplicate webhook causes no second posting
- a payment matching no invoice goes to an 'unmatched' queue, never lost
- a settlement webhook creates a receipt and allocations through the SOC-107 model, keyed by the provider event id
- an unmatched payment is credited to the suspense account and appears in the unmatched list
- a resident statement of account shows invoices, receipts, notes, interest and waivers with a running balance (GET /api/v1/me/units/{unitId}/statement)

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read society B.
- MANDATORY idempotency test: a repeated call/webhook/event causes no duplicate effect.


## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
