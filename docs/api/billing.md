# Billing and money-in API (planned contract)

**Status: Planned. Nothing on this page is built.** It is the agreed shape for the billing engine and
for money coming in, written before the code so that the tickets fit together. Reviewers may change
any of it in the implementing PRs. Built finance endpoints are documented in
[financial statements](financial-statements.md) and [payouts](payouts.md).

The reasons for each part are in the change register, `docs/reviews/nobrokerhood-comparison-changes.md`,
under the item ids given in brackets (for example FIN-02). The journal for every event is in
[billing journals](billing-journals.md).

| Part | Items | Ticket |
|---|---|---|
| Bill heads, charge rules, bill series, bill runs, invoices, GST | FIN-02, FIN-17, RES-04, PRK-03 | Planned (SOC-101) |
| Corrections: cancel, credit notes, debit notes | FIN-07 | Planned (SOC-101) |
| Bill documents | FIN-14 | Planned (SOC-101; file grants SOC-52) |
| Resident dues and invoices | FIN-13 | Planned (SOC-101) |
| Resident statement of account; VAN/UPI receipts | FIN-13, FIN-03 | Planned (SOC-103) |
| General receipts, allocation, advances, claims, bounces | FIN-03 | Planned (SOC-107) |
| Bank statements and suspense | FIN-04 | Planned (SOC-108) |
| Interest, waivers, disputes, deferments, arrears | FIN-05 | Planned (SOC-104) |
| Reminder rules | FIN-06 | Planned (SOC-104; job runs SOC-23; quiet hours SOC-33) |

## Conventions

These endpoints follow the shared API conventions (SOC-50):

- **Tenant from the token.** The society is always the verified token's society
  ([request society context](request-tenancy.md)). Another society's record returns `404`.
- **Money in paise.** Every amount is an integer in minor units and its field name ends in `Minor`.
- **Dates.** Bill dates, due dates and "as of" dates are society-local `LocalDate` values. Instants
  are UTC. The society's timezone and business date come from SOC-23.
- **Lists** use keyset paging: `?cursor=...&limit=...` returns `{ "items": [...], "nextCursor": "..." }`,
  where `nextCursor` is `null` on the last page.
- **Writes.** Every `POST` that creates or moves money takes an `Idempotency-Key` header. Every state
  change on an existing record takes `expectedVersion` in the body; a stale version returns `409`.
- **Errors** use `application/problem+json` with a `code` of the form `SOC-<status>-<SLUG>`, for
  example `SOC-409-BILL-RUN-STATE`.
- **Roles.** Treasury endpoints are for `TREASURER`; reads also allow `SECRETARY` and `AUDITOR`.
  Approvals need a different user from the maker. The final role matrix is SOC-51. Resident endpoints
  use unit-scoped object checks (SOC-19).

## Approved billing decisions

- A society configures and activates monthly billing once. The scheduler automatically previews
  and posts the first and subsequent due runs. Treasury can review the preview and resolve failed
  units. Billing cadence is independent of accounting-period length.
- ACTIVE units are eligible regardless of occupancy; VACANT units are exempt by default, with a
  society override and head-specific rules. INACTIVE units are excluded.
- A Secretary adding or approving a new unit selects the first billing treatment: the next regular
  cycle or a prorated current cycle, with an effective date. Duplicates are prohibited across runs.
- The first registered owner is designated primary, and the Secretary may change the designation
  to an existing co-owner using dated, audited history. The primary owner is the default payer
  unless an effective `unit_payer` assignment exists. The unit-administration follow-up introduces
  this designation before SOC-101; SOC-61 applies it to future ownership transfers.
- A credit note reduces the original invoice's liability. Excess credit on a fully or partially
  paid invoice belongs to the original liable payer. SOC-107 applies it to that payer's next invoice,
  or supports a maker-checker refund. A later owner or tenant does not inherit that credit.

The initial versioned billing settings are in [SOC-53](society-settings.md).

## Bill heads, charge rules and series (FIN-02, FIN-17, PRK-03)

A **bill head** is one line a member can be billed for: maintenance, sinking fund, repair fund,
water, parking and so on.

| Table | Key fields |
|---|---|
| `bill_head` | `code`, `name`, `income_account_id`, `receivable_account_id`, `gst_applicable`, `sac_code`, `interest_bearing`, `status` |
| `charge_rule` | `bill_head_id`, `basis`, `rate_minor` or `rate_table`, `applies_to_vacant`, `valid_during` (date range), `version` |
| `bill_series` | `prefix`, `next_number`, `financial_year` |
| `tax_rule` | `category`, `rate_bps`, `valid_during`, `authority_ref` |

Tax rules are listed and added at `GET, POST /api/v1/billing/tax-rules` (`TREASURER`). A new rate is a
new dated row, never an edit.

`charge_rule.basis` is one of:

| Basis | Meaning |
|---|---|
| `FLAT` | The same amount per unit. |
| `PER_SQFT_CARPET` / `PER_SQFT_SUPER` | Rate times the unit's carpet or super built-up area. |
| `BY_UNIT_TYPE` | A rate table keyed by unit type. |
| `METERED` | From meter readings (later add-on). |
| `PERCENT_OF_HEAD` | A percentage of another head on the same bill. |
| `PER_ALLOTTED_SLOT{vehicleKind}` | Per parking slot allotted to the unit on the bill date (PRK-03, needs SOC-127). |

Rules are dated and versioned. A bill run records the rule versions it used, so a later rate change
never alters a posted bill.

GST fields exist from the first bill (FIN-17). Adding them after invoices exist would mean a data
migration on immutable rows. Which heads are taxable, and above what limit, is a society setting
(GSTIN and threshold policy) that a chartered accountant must review before the pilot (inferred).

| Method | Path | Role |
|---|---|---|
| `GET`, `POST` | `/api/v1/billing/heads` | `TREASURER` (read: also `SECRETARY`, `AUDITOR`) |
| `PATCH` | `/api/v1/billing/heads/{id}` (`expectedVersion`) | `TREASURER` |
| `GET`, `POST` | `/api/v1/billing/charge-rules` | `TREASURER` (read: also `SECRETARY`, `AUDITOR`) |
| `GET`, `POST` | `/api/v1/billing/series` | `TREASURER` |

## Bill runs (FIN-02)

A **bill run** raises one invoice per eligible unit for a billing period. It is previewed before it
posts, because a posted journal can only be reversed, never deleted.

```mermaid
stateDiagram-v2
    [*] --> DRAFT: POST /billing/runs
    DRAFT --> PREVIEWED: POST /preview
    PREVIEWED --> DRAFT: inputs changed (re-preview needed)
    PREVIEWED --> POSTING: POST /post (expectedVersion)
    POSTING --> POSTED: every invoice posted
    POSTING --> PARTIALLY_POSTED: an invoice could not post
    PARTIALLY_POSTED --> POSTING: POST /retry
    PARTIALLY_POSTED --> POSTED: POST /cancel-unposted
    DRAFT --> CANCELLED: POST /cancel
    PREVIEWED --> CANCELLED: POST /cancel
    POSTED --> [*]
    CANCELLED --> [*]
```

| Method | Path | Result |
|---|---|---|
| `POST` | `/api/v1/billing/runs {periodFrom, periodTo, billDate, dueOn, graceDays, seriesId}` | `201`, `DRAFT` |
| `POST` | `/api/v1/billing/runs/{id}/preview` | `200`, `PREVIEWED`, with rows, totals and warnings |
| `POST` | `/api/v1/billing/runs/{id}/post {expectedVersion}` | `202`, `POSTING`, with a job id |
| `POST` | `/api/v1/billing/runs/{id}/cancel {reason, expectedVersion}` | `200`, `CANCELLED` (only before posting) |
| `POST` | `/api/v1/billing/runs/{id}/retry {expectedVersion}` | `202`, `POSTING` again, for the units that did not post |
| `POST` | `/api/v1/billing/runs/{id}/cancel-unposted {reason, expectedVersion}` | `200`, `POSTED`; the units that did not post are listed on the run and get no invoice |
| `GET` | `/api/v1/billing/runs?status&cursor` and `/api/v1/billing/runs/{id}` | The run and its state |

**Preview warnings** include:

- a unit with no payer on the bill date (RES-04);
- a zero-area unit under an area-based rule;
- a vacant unit, and whether the vacant rule applied;
- a unit already billed for an overlapping period and head (the post refuses duplicates);
- a taxable head while the society's GST setting is missing;
- a bill date with no `OPEN` accounting period (SOC-100 part 2).

**Posting** writes one balanced journal per invoice (Dr member receivable, Cr income per head, Cr
output tax) in an `OPEN` period, with the invoice and a `billing.invoice.raised` outbox event in the
same transaction. `UNIQUE (tenant_id, run_id, unit_id)` makes a resumed job safe: a unit already
invoiced is skipped. `POSTING` cannot be cancelled. If an invoice cannot post (for example, its period
closed during the run), the job posts the rest and the run becomes `PARTIALLY_POSTED`, listing each
failed unit and its reason. The treasurer retries those units once the cause is fixed, or cancels
the unposted rest. A wrong posted run is corrected by cancelling or
crediting its invoices.

## Invoices (FIN-02, RES-04, FIN-17)

| Table | Key fields |
|---|---|
| `invoice` | `run_id` (null for an ad-hoc bill), `unit_id`, `liable_membership_id`, `unit_snapshot`, `number`, `bill_date`, `due_on`, `total_minor`, `tax_minor`, `txn_id`, `status`, `version`; `UNIQUE (tenant_id, run_id, unit_id)`, `UNIQUE (tenant_id, number)` |
| `invoice_line` | `invoice_id`, `bill_head_id`, `basis_snapshot`, `amount_minor`, `cgst_minor`, `sgst_minor`, `igst_minor` |

- `liable_membership_id` is the unit's payer on the bill date (`unit_payer`, RES-04). It is frozen on
  the invoice. A later sale or change of tenant never moves an old bill to the new family.
- `unit_snapshot` freezes the unit's label, wing and area as billed.
- `basis_snapshot` records how each line was computed (rule version, rate, area or slot count), so a
  member can see why they owe it.

```mermaid
stateDiagram-v2
    [*] --> OPEN: posted
    OPEN --> PART_PAID: part allocated
    OPEN --> PAID: fully allocated or credited
    PART_PAID --> PAID: rest allocated or credited
    PART_PAID --> OPEN: allocation reversed (bounce)
    PAID --> PART_PAID: allocation reversed
    PAID --> OPEN: allocation reversed
    OPEN --> CANCELLED: cancel (nothing allocated)
    PAID --> [*]
    CANCELLED --> [*]
```

`PAID` means nothing is outstanding, whether receipts, an advance, a credit note or a waiver cleared
it. "Overdue" is not a status. It is computed from `due_on` and the society's business date.

| Method | Path | Role |
|---|---|---|
| `GET` | `/api/v1/billing/invoices?unitId&status&cursor` | `TREASURER`, `SECRETARY`, `AUDITOR` |
| `GET` | `/api/v1/billing/invoices/{id}` | same |
| `POST` | `/api/v1/billing/invoices {unitId, billDate, dueOn, lines[]}` | `TREASURER` (ad-hoc bill; same posting path) |

## Corrections (FIN-07)

Societix has no edit or delete for a posted bill. Every correction is a new, linked journal.

| Method | Path | Rule |
|---|---|---|
| `POST` | `/api/v1/billing/invoices/{id}/cancel {reason, expectedVersion}` | Only when nothing is allocated to the invoice. Posts a full reversal (`reverses_txn`). Otherwise `409`. |
| `POST` | `/api/v1/billing/credit-notes {invoiceId, lines[], reason}` | Reduces an invoice. Posts its own journal, linked to the invoice, reversing income and tax. |
| `POST` | `/api/v1/billing/debit-notes {unitId, lines[], reason}` | Adds a charge outside a bill run. Same shape as an invoice. |
| `POST` | `/api/v1/billing/notes/{id}/approve {expectedVersion}` | Needed above a society threshold (SOC-53 setting). The approver must be a different user from the maker. |

Credit and debit notes appear in the member's statement of account. If a credit reduces the
invoice below what was already allocated, keep the excess as a credit tied to the original liable
payer for future allocation or an approved SOC-107 refund.

## Bill documents (FIN-14)

- The PDF is rendered once, at posting, from the invoice and the `billing_settings` in force then
  (letterhead, registration number, GSTIN, notes). It is stored immutably with its SHA-256.
- It is never regenerated from later settings, so the document always matches what was sent.
- `GET /api/v1/billing/invoices/{id}/document` returns a short-lived download grant from the private
  file service (SOC-52), not the file itself.
- Delivery goes through SOC-30, with the unit's payment link (SOC-102).
- A credit or debit note gets its own document.

## Receipts and allocation (FIN-03)

One money-in model for every method. SOC-103's VAN/UPI webhook creates receipts through the same
path, so "zero-touch" is the happy path of the general model, not a separate one.

| Table | Key fields |
|---|---|
| `receipt` | `number`, `unit_id`, `payer_membership_id`, `method` (`VAN_UPI`, `BANK_TRANSFER`, `CHEQUE`, `CASH`, `ADJUSTMENT`; a `CASH` receipt debits `1100` Cash in hand instead of the bank), `instrument_ref`, `instrument_date`, `bank_account_id`, `amount_minor`, `received_on`, `status` (`RECORDED`, `CLEARED`, `BOUNCED`, `REVERSED`), `txn_id`, `source_event_id` (unique) |
| `receipt_allocation` | `receipt_id`, `invoice_id`, `amount_minor` (> 0), `reversed_by` |
| `unit_advance` | The unit's unapplied balance (a liability), with credit-note excess attributed to the original liable payer |
| `payment_claim` | `unit_id`, `claimed_by`, `amount_minor`, `method`, `reference`, `paid_on`, `proof_file_id`, `status` (`PENDING`, `ACCEPTED`, `REJECTED`), `receipt_id` |

| Method | Path | Role |
|---|---|---|
| `POST` | `/api/v1/billing/receipts {unitId, amountMinor, method, instrumentRef, receivedOn, allocations?}` | `TREASURER` |
| `GET` | `/api/v1/billing/receipts?unitId&status&cursor` and `/api/v1/billing/receipts/{id}` | `TREASURER`, `SECRETARY`, `AUDITOR` |
| `POST` | `/api/v1/billing/receipts/{id}/bounce {reason, bankChargesMinor, expectedVersion}` | `TREASURER` |
| `POST` | `/api/v1/billing/payment-claims/{id}/decision {decision, reason, expectedVersion}` | `TREASURER` |
| `POST` | `/api/v1/billing/units/{unitId}/advance-refunds {amountMinor, bankAccountId, reason}` | `TREASURER` (maker); posts journal 11 in [billing-journals.md](billing-journals.md) |
| `POST` | `/api/v1/billing/advance-refunds/{id}/approve {expectedVersion}` | A different committee member (checker) |

- **Allocation.** When `allocations` is omitted, the oldest dues are paid first. Interest-first or
  principal-first is a society policy (SOC-53). Allocation locks the receipt and the invoices in a
  stable order.
- **Advances.** Any remainder goes to the unit's advance. It is applied to a later invoice by an
  allocation, and it can be refunded through an advance refund (maker and a different checker), which
  posts Dr advances / Cr bank.
- **Claims.** A resident reports a payment made outside Societix, with proof. Accepting the claim
  creates a receipt. Rejecting it needs a reason.
- **Bounce.** Posts a reversal of the receipt journal, reverses its allocations (the invoices
  re-open), and optionally raises a bounce-charge invoice where the bylaws allow it.
- **Cleared.** A receipt moves to `CLEARED` when it is matched to a bank-statement line (FIN-04).

## Bank statements and suspense (FIN-04)

| Table | Key fields |
|---|---|
| `bank_statement_import` | `tenant_id`, `id`, `bank_account_id`, `file_id`, `period`, `status` |
| `bank_statement_line` | `tenant_id`, `id`, `import_id`, `value_on`, `amount_minor`, `direction`, `reference`, `narration_hash`, `UNIQUE(tenant_id, bank_account_id, value_on, amount_minor, reference)` |
| `reconciliation_match` | `tenant_id`, `statement_line_id`, `ledger_transaction_id`, `matched_by`, `matched_at` |

| Method | Path | Result |
|---|---|---|
| `POST` | `/api/v1/bank-statements` | Upload a statement file; `202` with a job |
| `GET` | `/api/v1/bank-statements/{id}/lines?status=UNMATCHED&cursor` | Unmatched lines |
| `POST` | `/api/v1/reconciliation-matches {statementLineId, ledgerTransactionId}` | Match a line to a journal |
| `POST` | `/api/v1/billing/suspense/{lineId}/allocate {unitId}` | Move unidentified money to a unit as a receipt |

Statement lines are unique per bank account, value date, amount and reference, so a re-uploaded
statement adds nothing. Money that cannot be identified sits in an `UNMATCHED_RECEIPTS` suspense
liability until it is allocated. It is never guessed onto a unit, and never lost.

## Arrears, interest, waivers, disputes and deferments (FIN-05)

| Table | Key fields |
|---|---|
| `interest_rule` | `bill_head_id`, `method` (`SIMPLE_PA`, `COMPOUND_MONTHLY`, `FLAT_LATE_FEE`), `rate_bps`, `grace_days`, `min_charge_minor`, `cap_rule`, `rounding` (`PAISE`, `RUPEE`), `bylaw_reference`, `valid_during` |
| `interest_assessment` | `invoice_id`, `as_of`, `basis_minor`, `rule_id`, `amount_minor`, `txn_id` |
| `dues_waiver` | `invoice_id`, `component` (`INTEREST`, `LATE_FEE`, `PRINCIPAL`), `amount_minor`, `reason`, `requested_by`, `approved_by`, with `approved_by <> requested_by`, `status` (`REQUESTED`, `APPROVED`, `REJECTED`, `WITHDRAWN`) |
| `dues_dispute` | `invoice_id`, `raised_by`, `reason`, `status` (`OPEN`, `UPHELD`, `REJECTED`, `WITHDRAWN`), `resolution_reason` |
| `billing_deferment` | `unit_id`, `bill_head_id`, `pause_from`, `resume_on`, `reason` |

**Interest caps are society configuration, taken from the society's registered bylaws.** Societix
does not assume any state's cap or rate. Each rule records its `bylaw_reference`, so every interest
line can be traced to the bylaw that allows it.

An interest assessment posts its own journal, either as a line on the next bill or as a debit note;
SOC-104 picks one. Each `(invoice, as_of)` is assessed once.

| Method | Path | Role |
|---|---|---|
| `GET` | `/api/v1/billing/arrears?asOf&minAmountMinor&cursor` | `TREASURER`, `SECRETARY`, `AUDITOR` |
| `GET`, `POST` | `/api/v1/billing/interest-rules` | `TREASURER` |
| `POST` | `/api/v1/billing/waivers {invoiceId, component, amountMinor, reason}` | `TREASURER` (maker) |
| `POST` | `/api/v1/billing/waivers/{id}/approve {expectedVersion}` | A different user (checker) |
| `POST` | `/api/v1/billing/waivers/{id}/reject {reason, expectedVersion}` | A different user (checker) |
| `POST` | `/api/v1/billing/waivers/{id}/withdraw {expectedVersion}` | The requester, before a decision |
| `POST` | `/api/v1/billing/disputes {invoiceId, reason}` | `TREASURER` (residents use the resident endpoint) |
| `POST` | `/api/v1/billing/disputes/{id}/resolve {outcome, reason, expectedVersion}` | `TREASURER`; `outcome` is `UPHELD` (corrected by a credit note) or `REJECTED`. Reminders resume |
| `POST` | `/api/v1/billing/deferments {unitId, billHeadId, pauseFrom, resumeOn, reason}` | `TREASURER` |

The arrears response gives, per unit: `principalMinor`, `interestMinor`, `lateFeeMinor`,
`advanceMinor`, `oldestDueOn` and `ageingBucket`. Waivers are shown separately from interest
charged.

## Reminders (FIN-06)

The reminder cadence is a rule table, not fixed days.

| Table | Key fields |
|---|---|
| `reminder_rule` | `step`, `days_after_due`, `channel_set`, `template_key`, `min_outstanding_minor`, `applies_to_bill_heads`, `active` |

- The M1 cadence (+1, +10, +15, +30 days) is seeded as the default rules. A society can change them
  through `GET /api/v1/billing/reminder-rules` and
  `PUT /api/v1/billing/reminder-rules/{step} {daysAfterDue, channelSet, templateKey, minOutstandingMinor, active, expectedVersion}`
  (`TREASURER`).
- Each step for an invoice is claimed in the tenant `job_run` ledger with the key
  `(invoice_id, step)` (SOC-23), so a retried job never sends twice.
- A step is skipped once the invoice is paid (or below `min_outstanding_minor`), while a dispute is
  open, or while a deferment covers it.
- Days are counted on the society's local calendar (SOC-23). Messages respect quiet hours (SOC-33).
- Reminders only send messages. Interest comes from `interest_rule`, not from a reminder step.

## Resident endpoints (FIN-13)

Residents see their own unit's money in one place. Every path is under the unit, so one unit-scoped
object check (SOC-19) guards all of them. The caller must be the unit's liable member or a current
owner; who else may see a unit's dues is settled in SOC-19.

| Method | Path | Result |
|---|---|---|
| `GET` | `/api/v1/me/units/{unitId}/dues` | Outstanding by invoice, with principal, interest and advance |
| `GET` | `/api/v1/me/units/{unitId}/statement?from&to` | Invoices, receipts, notes, interest and waivers with a running balance |
| `GET` | `/api/v1/me/units/{unitId}/invoices?cursor` and `/invoices/{invoiceId}` | Invoices with their lines and `basis_snapshot` |
| `GET` | `/api/v1/me/units/{unitId}/invoices/{invoiceId}/document` | A short-lived download grant (SOC-52) |
| `POST` | `/api/v1/me/units/{unitId}/invoices/{invoiceId}/dispute {reason}` | Opens a dispute; pauses reminders for that invoice |
| `POST` | `/api/v1/me/units/{unitId}/invoices/{invoiceId}/dispute/withdraw {expectedVersion}` | Withdraws the caller's open dispute (at most one `OPEN` dispute per invoice; stale version returns `409`); reminders resume |
| `POST` | `/api/v1/me/units/{unitId}/payment-claims {amountMinor, method, reference, paidOn, proofFileId}` | Reports a payment made outside Societix |

## Events

`billing.invoice.raised` is already named in the backlog. Further events (receipt recorded,
receipt bounced, invoice cancelled, note posted) are written to the outbox in the same transaction
as the journal. Since SOC-24, `OutboxWriter` refuses a type that is not registered, so each type is
declared in billing's `EventTypeDeclarations` (`CONSUMED`, `AUDIT_ONLY` or `AWAITING_CONSUMER`) and in
[`events.md`](events.md#event-types-and-consumers) before it ships.

## Do-not-copy rules

These are deliberate differences from the comparator. They are not gaps.

- **DNC-03. Never delete posted entries.** No setting, role or look-back window allows deleting a
  posted journal, invoice, receipt or note. Corrections are reversals and adjustments in an open
  period, and closed periods stay sealed (SOC-100 part 2).
- **DNC-11. Never restrict essential services for defaulters.** Arrears never block gate entry,
  visitor approval for the household, emergency features, notices, or access to the member's own
  statements and dispute tools. A society may restrict only discretionary amenities (for example
  party-hall booking), and only where a bylaw says so. The restriction records that bylaw reference.
  Legal risk is inferred; confirm with counsel.

## Open questions

1. Prorating a bill when a unit changes payer mid-period (RES-04 keeps old bills on the old payer;
   the proration rule is not yet chosen).
2. Interest as a bill line or as a debit note (SOC-104).
3. Whether a tenant who is not the liable member may see the unit's dues (SOC-19).
