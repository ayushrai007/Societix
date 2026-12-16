# SOC-200 — Full-history import and retained source data (plan, not built)

**Status:** Planned. No code or migration exists. SOC-200 waits for
[SOC-100 part 2](SOC-100-accounting-periods.md), because nothing can post before periods exist.
**Who should read it:** whoever builds SOC-200, SOC-201, SOC-202 or SOC-203, or reviews their privacy
impact.

## The decision (2026-12-15)

SOC-100's plan asked whether a new society brings its full accounting history or only its balances
on one date. **Decided on 2026-12-15:**

1. Import the **full transaction history**.
2. **Keep every other piece of source data** that Societix does not use yet, so a later feature or
   support request can use it.

There is no separate endpoint for loading balances. Everything goes through the import job.

Rules marked **[Decided]** follow directly from that decision or its instructions. Rules marked
**[Proposed]** are details worked out to make it safe, for the team to confirm in review.

## Import flow

1. Upload the export through the private file service (SOC-52), then
   `POST /api/v1/imports {kind: UNITS | MEMBERS | LEDGER_HISTORY, fileId}`. It returns `202` and a job.
2. Preview with `GET /api/v1/imports/{id}`: rows, row-level errors, unmapped ledgers, the periods that
   will be created, and the source data that will be kept without being used.
3. Map source ledgers with `PUT /api/v1/imports/mappings/{system}`.
4. Commit with `POST /api/v1/imports/{id}/commit` and `expectedVersion`. For `LEDGER_HISTORY` the
   `TREASURER` makes the request and a different `SECRETARY` or `AUDITOR` approves it.
5. Verify the balances (SOC-202).
6. Close the imported periods with maker-checker.

## Posting the history

### Periods for earlier years

- **[Decided]** Onboarding creates only the current financial year. SOC-200 adds the earlier years
  through a **dedicated import path**, in the society's own mode: monthly, annual, or manual ranges
  listed in the import request.
- **[Proposed]** The new periods run from the start of the financial year that contains the export's
  first date to the day before the society's earliest existing period. They leave no gap or overlap and
  stay inside one financial year each. This is the only exception to the plan's rule that a new period
  follows the latest one (R8.2).
- **[Proposed]** The commit is refused with `409` if the society already has a `CLOSED` period. Adding
  older history would change the balances that period was closed on.
- The commit approval covers the new periods. Creating them writes the usual period events.

### The starting journal

- **[Decided]** An export rarely begins when the society did, so its first date already has balances.
  They are posted as **one balanced journal** on that date, before any other entry. Without it, the
  imported history cannot tie out to the source.
- Member dues are one line per unit, so each member's statement also starts correctly.
- **[Proposed]** If the source's starting balances do not balance, the preview shows the difference and
  the commit is refused. Societix never adds a balancing line of its own.
- **[Proposed]** When the history comes as several files, for example one per year, only the earliest
  file's starting balances are posted. Each later file's starting balances are compared with the
  computed balances, and a difference blocks the commit.

### The entries

- **[Decided]** Each source voucher becomes an `ORDINARY` ledger transaction on its original date,
  tagged with the import source. V11 already has the columns: `source_type` names the system (for
  example `IMPORT_TALLY`), `source_ref` holds the source key, and `idempotency_key` is built from both.
  The `ORDINARY` type comes from V17 (PR #43).
- **[Decided]** Source keys are stable, so running the same file again posts nothing twice.
- **[Proposed]** Use the source's own voucher identifier where there is one. Where there is none (most
  Excel files), derive the key from fields that do not change between exports, and document how.
- **[Proposed]** A known key with different content is reported as a conflict. It is never overwritten;
  a correction is a reversal (DNC-03).
- **[Proposed]** An entry whose date no open period accepts is an error. The rule that moves automated
  postings to the current period (R7.5) does not apply to imports, because it would falsify the history.
- **[Proposed]** The import is silent. It creates no bills, reminders, late fees, payouts or resident
  messages.
- **[Proposed]** Vouchers that are not accounting entries (cancelled, draft, or memo vouchers) are kept
  as source data and listed in the report, not posted.

### Which ledgers must be mapped

- **[Decided]** A source ledger with a non-zero balance must be mapped before commit. Keeping it as
  source data is **not** a way to skip a balance.
- **[Proposed]** Full history needs one more rule: a ledger used by any voucher being posted must be
  mapped too, even if its balance is now zero. Otherwise that voucher would be missing a line and could
  not balance.

### Verifying and closing

- SOC-202 compares each mapped account with the source at the starting date, at every period end the
  source can report, and at the last imported date.
- **[Decided]** The earlier years' periods are then closed with the normal maker-checker steps, in date
  order.
- **[Proposed]** Closing is refused until SOC-202 marks the import verified.
- **[Proposed]** The last imported date is the cut-over date. After it, the parallel run (SOC-203) only
  compares the old system's entries. It does not import them, so nothing is counted twice.

## Retained source data

**[Decided]** Societix keeps two things for each society:

| What | How it is kept |
|---|---|
| The original export file | Private storage through SOC-52, with its SHA-256 checksum |
| Every unmapped record or field | One row per source record: import job, system, record type, source key, the raw values, and the importer version that read it |

**What it is for.** Adding a feature later, answering a support question, or checking what an import
did. A later importer version can query it and process it again. That run is a new job with its own
preview and approval, and the source keys stop duplicates. A new financial effect on a closed period
is posted as an adjustment in the current open period. This is a separate adjustment job, not a history
import, so the `409` rule and the original-date rule above do not apply to it.

**It is never part of the books.** Retained data does not appear in ledgers, statements, reports,
dashboards, search or copilot answers. The import report lists it as "kept, not used".

### Privacy rules

The data may contain residents' names, phone numbers and dues, so:

- **Isolation:** every table has `tenant_id` and forced, fail-closed RLS, with a cross-tenant test.
- **[Proposed] Restricted access:** only the society's `TREASURER` and `AUDITOR` can read it, and the
  importer can process it. Every read and download is written to the access log (SOC-144).
- **Stated purpose:** the purpose above is shown to the society before upload and recorded in SOC-143's
  data map. Counsel should confirm that "possible later features" is specific enough under the DPDP
  Act (inferred concern).
- **Rights requests:** SOC-143's access and erasure requests cover this data. **[Proposed]** Erasure
  removes the person's fields from the retained rows. The original file is replaced by a redacted copy
  with a new checksum, or deleted, and a deletion record is written.
- **Data we must not hold (DNC-02, DNC-12):** health or quarantine data is never retained. Gate visitor
  data follows the 30-day limit. The report counts what was dropped for this reason. If a file contains
  such data, only a copy without it is kept.

### SOC-201 (MyGate) keeps its leftovers the same way

**Yes, with the limits above.** Unmapped resident, unit and vehicle data is retained under the same
tables and rules. Visitor history is the exception. A visitor's personal data is never kept beyond 30
days after the visit ended or, when no end is recorded, after arrival (DNC-12), so older visits lose those fields on import and recent ones are
purged on time. The original MyGate file is kept only as a copy with that data removed.

## Open questions

1. **How long is retained source data kept?** This is undecided, and no number is proposed here. Both
   the original file and the retained rows need a retention rule. **[Proposed]** SOC-200 must not take
   a real society's export until this is answered.
2. How do a member's imported arrears become payable items in SOC-101, SOC-103 and SOC-104? The import
   creates ledger entries, not bills.
3. How should year-end closing journals in the source be handled? Posted as they are, they would zero
   income and expenditure for any date range that contains them (see R5.4 in the periods plan).
4. SOC-200 was sized at 3 points before this decision. It needs a new estimate, and probably a split.
