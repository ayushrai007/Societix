# SOC-101 — Multi-formula billing engine

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-101** · component **Treasury** · suggested sprint **W3** ·
size **3 point(s)** · priority **Highest**.

## Goal
Generate monthly invoices for approved SOC-14 units. Configure each society's base maintenance plan and rates for flat-rate or carpet-area billing. SOC-101 owns the policy for whether vacant units are billed. Metered water is a later add-on; keep charge composition extensible for a future decorator without adding meter data to SOC-14.

## Preconditions (must already exist)
SOC-14 (approved unit and occupancy records), SOC-20, SOC-100.
Also required after the 2026-12 review: SOC-17 (ownership, for the default payer), SOC-18 (unit attributes the formulas read), SOC-23 (business date), SOC-52 (bill documents), SOC-19 (resident endpoints), SOC-53 (versioned society settings), and the unit-administration follow-up for Secretary-created units and dated primary-owner designation.
If a precondition is missing, **stop and tell me** instead of building around it.

> **Accounting periods (SOC-100 part 2):** ledger postings need an accounting period that accepts
> them. Once SOC-100 part 2A has merged, resolve it through SOC-100's shared period method rather
> than querying `accounting_period` directly. This is an automated posting, so follow rule R7.5 in
> [`SOC-100-accounting-periods.md`](../../../delivery/tasks/SOC-100-accounting-periods.md): if the
> event's date is in a period that is not `OPEN`, post on the processing date in the current `OPEN`
> period instead of failing.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: FIN-02, FIN-07, FIN-13, FIN-14, FIN-17, RES-04, PRK-03.

- FIN-02: bill_head, charge_rule (FLAT, PER_SQFT_CARPET, PER_SQFT_SUPER, BY_UNIT_TYPE, METERED, PERCENT_OF_HEAD, PER_ALLOTTED_SLOT from PRK-03), bill_series, bill_run (DRAFT, PREVIEWED, POSTING, POSTED, CANCELLED) and invoice/invoice_line as in docs/api/billing.md. A preview matters more here than elsewhere because the ledger is immutable: a wrong run can only be reversed.
- RES-04: unit_payer(unit, membership, valid_during) with one payer at a time; invoice.liable_membership_id and unit_snapshot are frozen at issue. A departing tenant's arrears never move to the next household.
- FIN-17: GST applicability must be reviewed by a chartered accountant before the pilot; the per-member monthly limit and turnover threshold are commonly cited (inferred; verify).
- FIN-07: corrections are reversals (cancel when nothing is allocated; credit/debit notes linked by reverses_txn or source_ref).
- FIN-13 and FIN-14: resident endpoints use SOC-19's unit policy; bill documents use SOC-52 grants.
- Journal examples to use as test fixtures: docs/api/billing-journals.md (FIN-15).

### Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.
- **DNC-11:** Never restrict essential services for defaulters (gate entry, visitor approval for the household, emergency features, notices, the member's own statements and dispute tools). Only discretionary amenities may be restricted, and only where a bylaw says so, with the bylaw reference recorded.

## Data model and contract (from the comparison review)
Restored from review item RES-04. Field and state names are the starting design; a change needs a reason in the review register.
- `unit_payer(tenant_id, unit_id, membership_id, valid_during daterange, set_by)` with an exclusion constraint: one payer per unit at a time.
- Default payer: the designated primary owner on the bill date. The unit-administration follow-up to SOC-17 designates the first registered owner as primary and allows the Secretary to change that designation to an existing co-owner with dated, audited history. An owner may delegate to a current tenant through `unit_payer`.
- API: `GET /api/v1/units/{unitId}/payer` and `PUT /api/v1/units/{unitId}/payer {membershipId, validFrom}` (an owner of the unit or the secretary); audited.
- Each `invoice` stores `liable_membership_id` and a `unit_snapshot` at issue.
- Receivable lines are keyed by unit: V11 `ledger_entry` has no unit column, so a new migration (V23 or later) adds `unit_id` to receivable (`1200`) lines, and a unit's statement of account is built from them.

## Approved scope decisions
- Monthly generation is automatic from the first configured cycle, with a preview and an exception/retry path.
- ACTIVE units are eligible even with no occupancy; VACANT units are exempt by default with a society override, and INACTIVE units are excluded.
- The Secretary specifies the initial billing treatment when adding or approving a unit: next cycle or prorated current cycle, and the effective date.
- Use the dated primary-owner designation from the unit-administration follow-up as the default payer.
- A credit note on an already paid invoice creates excess credit for the original liable payer. SOC-107 applies it automatically to the same payer's next invoice or supports a maker-checker refund; never transfer it to a new payer. Include this approved decision in the SOC-101 and SOC-107 PR descriptions.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- can generate invoices for eligible approved units in a society according to its vacant-unit billing policy
- supports flat-rate and per-sq-ft at minimum
- billing type, rate, and vacant-unit eligibility are configurable per society
- raising an invoice writes a billing.invoice.raised event
- bill heads carry income and receivable accounts, GST applicability, SAC code and an interest-bearing flag; charge rules are versioned with validity dates (bases include flat, carpet or super area, unit type and allotted parking slot)
- a bill run is previewed before posting (rows, totals, warnings for units without a payer or area); posting is 202, idempotent, unique per (run, unit) and posts one balanced journal per invoice in an OPEN period
- each invoice freezes its liable membership (from a dated unit_payer, default the primary owner) and a unit snapshot; later occupancy changes never retarget it
- invoice lines carry CGST/SGST/IGST components and a dated tax_rule; GSTIN and threshold policy are society settings
- an invoice with nothing allocated can be cancelled by a full reversal; credit and debit notes post linked balanced journals and need a second approver above a society threshold
- the bill PDF is rendered at posting, stored immutably with its SHA-256 and served as a short-lived grant
- a resident sees their unit's dues and invoices with the basis of each line (GET /api/v1/me/units/{unitId}/dues, GET /api/v1/me/units/{unitId}/invoices/{invoiceId})
- the receivable-posting rule (an invoice debits the unit's receivable and a receipt credits it) is recorded as an ADR (PLT-24)
- a run whose invoice cannot post becomes PARTIALLY_POSTED with each failed unit and reason listed, and can be retried or have its unposted rest cancelled
- GET and PUT /api/v1/units/{unitId}/payer set a dated payer (an owner of the unit or the secretary; an owner may delegate to a current tenant) and are audited; with no payer set, the designated primary owner on the bill date is liable
- every receivable (1200) line carries its unit_id, added in a new migration (V23 or later), so a unit's statement is built from the ledger
- GET /api/v1/billing/invoices/{id}/history (committee roles, auditor) returns the invoice's audit-chain entries joined with its ledger reversals and notes (FIN-20)

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read society B.



## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
