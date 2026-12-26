# SOC-200 — Full-history import and retained source data (plan, not built)

**Status:** Part 1 built the file readers; part 2 built import jobs with a preview, ledger mapping
and a second reviewer's commit into existing open periods; part 3 builds earlier financial years through
the import path, with the rules decided on 2026-12-26 (see [Built in this part](#built-in-this-part)).
Verification is built by SOC-202 on a stacked branch ([SOC-202-balance-verification.md](SOC-202-balance-verification.md)).
File storage and retained source data are still to come.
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
**[Decided 2026-12-26]** were confirmed by the product owner on that date. Rules marked
**[Proposed]** are details worked out to make it safe, for the team to confirm in review.

## Built in this part

### Part 3: earlier financial years through the import path

Branch `fm/soc-200-earlier-years`, stacked on SOC-202 (#94, `fm/soc-202-balance-verification`), which is
stacked on #85. API: [imports.md](../../api/imports.md#earlier-financial-years-soc-200-part-3).

- **Migration `V59__import_earlier_financial_years.sql`** (V57 is SOC-168, V58 SOC-202; V60 is held by
  SOC-203): `import_manual_period` (ranges listed with the upload for earlier `MANUAL` years),
  `import_skipped_voucher` (year-end closing entries and cancelled vouchers: source key, type, number and
  date only) and `import_created_period` (the periods a commit created, with their year's mode). All three
  are insert-only, under forced fail-closed RLS, with no `UPDATE` or `DELETE` grant and guard triggers.
  `import_job` gains `closing_voucher_count` and the commit outcome: `opening_treatment`
  (`POSTED`, `COMPARED`, `NONE`), `opening_date` and `created_period_count`, written once with the move to
  `COMMITTED` (a trigger refuses any later change). `import_ledger_mapping` gains `profit_and_loss`, the
  reader's mark for the Profit & Loss ledger. Every commit writes `IMPORT_COMMITTED` to the audit chain;
  the allowlist keeps every earlier action.
- **Earlier periods** are planned in treasury (`EarlierPeriodPlanner`, behind
  `HistoryPostings.planEarlierPeriods` / `createEarlierPeriods`), so the period rules stay in treasury.
  The preview lists the periods the commit would create; the commit creates them under the society's
  period lock, with a `PERIOD_CREATED` event per period (actor: the committer; reason names the import)
  and one `treasury.period.created` outbox event per financial year (`importJobId` in the payload).
  Generated-mode years get `origin` `GENERATED`, manual ones `MANUAL`.
- **Later files** compare their opening balances with the ledger (`GET …/opening-comparison`, rule 3 by
  basis: `LaterFileOpening`, with `HistoryLedgerReads.accountPositions`) and post no opening journal, so
  the shared `opening` source key no longer conflicts. Verification (SOC-202) and the close guard use the
  job's own recorded opening date and treatment; a later file's `OPENING` checkpoint compares balances
  only, and its source opening balances get the ledger's carried earlier years' amounts
  (`VerificationCalculator.Inputs.openingCarry`), so income and expense by movement does not break
  verification.
- **Closed periods** (rule 2): `HistoryPostings.closedPeriodEndingOnOrAfter` finds the `CLOSED` period a
  commit would reach; the commit checks it for the earlier periods and for the earliest new journal, after
  leaving out journals already in the ledger unchanged.
- **Year-end closing entries** are detected by the readers (`YearEndClosing`), listed in
  `GET …/skipped-vouchers`, left out of the counts, the required ledgers and the posting, and left out of
  verification on both sides (Tally's stated closing balances are compared without them).
- **Tests:** `HistoryImportEarlierYearsIT` (monthly, annual and manual periods without a gap or overlap and
  their events; adding periods while one is `CLOSING` refused; with a `CLOSED` period, earlier periods and
  entries inside it refused naming the period while history after it imports; a later per-year file after
  a closed earlier year imports and verifies, the earlier year's unchanged export still imports, and the
  same export with a new voucher in the closed year is refused; two per-year files as Tally writes them,
  the second comparing instead of posting (income restarted at zero, the surplus in the Profit & Loss
  ledger) and a mismatch blocking with the difference shown; a Profit & Loss ledger mapped to a
  non-`EQUITY` account, or not recognised, said in the preview and refused; an earlier file after a later
  one refused; a zero-balance ledger used by a voucher must be mapped;
  closing entries listed and not posted, from Tally and from a sheet; a repeated file posts nothing and
  creates no period twice; closing the first new period waits for verification, then goes in date order;
  tenant isolation, roles and insert-only tables), `EarlierPeriodPlannerTest`, `LaterFileOpeningTest`,
  `ProfitAndLossLedgerTest`, a `VerificationCalculatorTest` case for the carried amounts, and reader tests
  for the closing-entry and Profit & Loss marks. `HistoryImportIT` changes one test: the "no open period"
  case now uses a date after the society's latest period (earlier dates now get periods). Its overlapping
  export again uses a `CLOSED` period, as #85 intended (the first build of part 3 had moved it to a
  `CLOSING` one because rule 2 then refused it).

### Part 2: import jobs, mapping and commit

Branch `fm/soc-200-import-jobs`, stacked on #84. API: [imports.md](../../api/imports.md).

- **Migration `V52__create_history_imports.sql`** (V49 to V51 are taken by #81 to #83, so it merges
  after them): `import_job` (kind `TALLY_XML` or `LEDGER_SHEET`; status `PREVIEWED`, `COMMITTING`,
  `COMMITTED`, `FAILED`, `CANCELLED`; `version` raised by the V24 trigger; file SHA-256 and size;
  `created_by`, `committed_by`, which the database keeps different; counts),
  `import_ledger_mapping` (source ledger name, opening balance, voucher count, and its target:
  account code, plus a unit or a bill head placeholder) and `import_row_error` (location and message
  only). Forced fail-closed RLS with the usual policy text and tenant-qualified foreign keys.
- **No file and no raw rows are stored.** That waits for the private file service (SOC-52, #69). So the
  commit takes the same file again and is refused unless its SHA-256 equals the job's: what is posted is
  exactly the file that was previewed and mapped.
- **Endpoints:** `POST /api/v1/imports` (multipart, `TREASURER` or `SECRETARY`, 20 MiB cap as a
  setting) reads the file and returns `202` with the previewed job; `GET /api/v1/imports/{id}` with
  `…/ledgers` and `…/errors` cursor pages; `PUT /api/v1/imports/{id}/mappings` with `expectedVersion`;
  `POST /api/v1/imports/{id}/commit` with `expectedVersion` and the file.
- **Commit rules:** refused while the job has read errors or is incomplete, while the opening balances
  do not balance, while a ledger with a non-zero balance or with vouchers is unmapped, when the caller
  created the job (`409 SOC-409-MAKER-CHECKER`: both kinds are financial), when the file differs, and
  when a new journal's date has no `OPEN` period. A journal already posted with the same content needs
  no open period, so an export that repeats an unchanged voucher from a closed period still imports
  its new vouchers; a changed one is still a `409`.
- **Posting** goes through a new treasury named interface, `treasury.posting.HistoryPostings`: the
  opening balances as one balanced `ORDINARY` journal (source key `opening`), then each non-cancelled
  voucher as an `ORDINARY` transaction on its own date, `source_type` `IMPORT_TALLY` or `IMPORT_SHEET`,
  `source_ref` the source key, idempotency key `import:<source_type>:<source key>`. A key already posted
  with the same content posts nothing; with other content it is a `409` conflict, never an overwrite.
  Narration is not posted (it may hold residents' personal data); the description is
  `Imported <type> <number>`.
- **One transaction, not `JobRuns`:** the commit is one reviewer's command, so it runs in the request
  and one transaction with a row lock on the job. `JobRuns` claims recurring background occurrences.
  `COMMITTING` and `FAILED` are reserved for an asynchronous commit once files are stored.
- **Tests:** `HistoryImportIT` (preview counts, ledger paging and errors without field values; stale
  mapping version; unmapped ledger; creator's commit; wrong file; a second reviewer's commit whose trial
  balance matches the source; retry and repeat post nothing twice; changed content is a conflict; a
  date with no open period; an overlapping export that repeats unchanged vouchers from a closed period
  posts only its new ones, and a changed voucher there is still a conflict; another society sees nothing; a ledger sheet preview).

### Not built in part 2

- Creating earlier financial years' periods through the import path, and the `409` for a `CLOSED`
  period: **built in part 3**.
- Storage of the file and retained source data (SOC-52), the retention job, and the download before
  deletion.
- A cancel command and an asynchronous commit. Later files' opening balances compared with computed
  balances: **built in part 3**. Verification, and the rule that a period holding an unverified import
  cannot close, are built by SOC-202 (stacked branch `fm/soc-202-balance-verification`).
- Posting member dues per unit: a `UNIT` or `BILL_HEAD` mapping is recorded, but posts to its account.

### Part 1: file readers

Branch `fm/soc-200-source-readers`. Plain Java in the `migration` module, package
`com.societix.migration.source`. No database, endpoint, job, storage or migration.

- **`TallyXmlReader`** streams a Tally export (`ENVELOPE/BODY/IMPORTDATA/REQUESTDATA/TALLYMESSAGE`) with
  StAX and reads:
  - `GROUP` → `SourceGroup(name, parentGroup, sourceKey)`;
  - `LEDGER` → `SourceLedger(name, parentGroup, openingBalanceMinor, sourceKey)`. The opening balance is
    in paise, **debit positive**: Tally's own sign (negative = debit) is reversed on read.
    An `OPENINGBALANCE` whose sign cannot be reversed in a 64-bit paise value (exactly
    -92233720368547758.08) is an error row, never a silently wrong sign.
    `SourceReadResult.openingBalanceDifferenceMinor()` is the sum, zero when the starting balances balance;
  - `VOUCHER` → `SourceVoucher(sourceKey, type, number, date, narration, cancelled, lines)` from
    `DATE` (YYYYMMDD), `VOUCHERTYPENAME` (else the `VCHTYPE` attribute), `VOUCHERNUMBER`, `NARRATION`,
    `ISCANCELLED` and every `ALLLEDGERENTRIES.LIST` / `LEDGERENTRIES.LIST` (`LEDGERNAME`, `AMOUNT`).
    Each line is `debitMinor` or `creditMinor`; a negative `AMOUNT` is a debit, and an
    `ISDEEMEDPOSITIVE` that disagrees with the sign is an error, as is a negative `AMOUNT` too large to
    turn into a debit (exactly -92233720368547758.08). Nested `BILLALLOCATIONS.LIST` amounts
    are ignored.
  - The source key is `GUID`, else the `REMOTEID` attribute. A record without one, or a key that repeats
    in the file, is an error.
- **`LedgerSheetReader`** reads a ledger sheet as CSV (RFC 4180: quoted commas, doubled quotes and line
  breaks) or `.xlsx` (first sheet). Columns `Date`, `Voucher Type`, `Voucher No`, `Ledger`, `Debit`,
  `Credit`, optional `Narration`, matched case-insensitively. Consecutive rows with the same type, number
  and date make one voucher; a row with those three blank continues the voucher above. Dates are
  day-first: `2024-04-01`, `01-04-2024`, `01/04/2024`, `01-Apr-2024`, `1-Apr-24`. Amounts may use digit
  grouping (`1,50,000.00`). **Derived source key:** `sheet:<type>|<number>|<date>`, since a sheet has no
  voucher identifier and those three fields do not change between exports, so the voucher number is
  required. A cancelled flag is not read from sheets.
- **Amounts** are converted to exact paise through `BigDecimal`. More than two decimals, exponents or
  any other text is an error, never rounded. In `.xlsx`, a numeric cell is first cut to the 15
  significant digits Excel shows, so floating-point noise is not mistaken for a third decimal.
- **Row-level errors.** Every problem is a `ReadError(location, message)` in the result, not an
  exception. A voucher with any error, or whose debits and credits differ, is left out of `vouchers()`
  and listed as an error. Messages and locations never quote narration or other field values (they may
  hold residents' personal data); they name the line, record number, voucher number or source key.
  `complete()` is false when reading stopped early (malformed file, or a limit reached); such a result
  must never be committed.
- **Safety.** DTDs and external entities are disabled (`SUPPORT_DTD=false`,
  `IS_SUPPORTING_EXTERNAL_ENTITIES=false`), so an XXE or entity-expansion file stops with an error and
  nothing is fetched. `ReadLimits` caps bytes (100 MB), XML elements or sheet rows (5 million) and listed
  errors (10,000); nesting is capped at 64 levels. Text is UTF-8 or UTF-16, with or without a BOM,
  decoded strictly. Tally's `&#4;` control-character references, which XML 1.0 forbids, are dropped
  before parsing. For `.xlsx`, POI's zip-bomb guards are set (minimum inflate ratio 0.01, 200 MB per
  entry, 10 million characters of text); formulas are never evaluated, only their cached values read;
  an Excel error cell is a row error.
- **Dependency:** `org.apache.poi:poi-ooxml` 5.5.1 (Maven Central), used only by `LedgerSheetReader`.
  POI's zip guards are JVM-wide settings; nothing else in Societix uses POI.
- **Tests:** `TallyXmlReaderTest`, `LedgerSheetReaderTest` and `MinorUnitsTest`, with sample files in
  `backend/src/test/resources/migration/`: balanced vouchers, an unbalanced voucher, a UTF-16 file with
  a BOM, an XXE file that must not resolve (and one pointing at a local file, which must not leak),
  malformed amounts and dates, opening balances, a CSV with quoted commas, a UTF-8 BOM CSV, an `.xlsx`
  with a formula cell, and a zip bomb.

### Not built in part 1, and why

- **Storage of the original file and of retained source data:** waits for the private file service
  (SOC-52, #69). The retention period is decided (open question 1 below): 1 year after verification,
  as a setting.
- **Import jobs, preview, endpoints, mapping and commit:** built in part 2 (above).
- **Migrations:** none in part 1; part 2 adds V52.
- **Units and members (`UNITS`, `MEMBERS` kinds), and Tally's optional or memo vouchers
  (`ISOPTIONAL`):** not read yet. Cancelled vouchers are read and marked `cancelled`, not posted.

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
- **[Decided 2026-12-26]** The new periods run from the start of the financial year that contains the
  export's first date to the day before the society's earliest existing period. They leave no gap or
  overlap and stay inside one financial year each, in the society's own mode for each year (monthly,
  annual, or manual ranges listed in the import request). This is the only exception to the plan's rule
  that a new period follows the latest one (R8.2). The commit approval covers creating them, with the
  usual period events. **Built in part 3**: the export's first date is the commit's opening date (the
  `openingDate` given, else the first voucher's). Manual ranges are the optional `periods` part of the
  upload. A generated year whose periods would not end exactly the day before the earliest period, ranges
  that leave a gap, overlap or fall outside the years added, ranges listed for a generated year, and a
  society with no period at all are shown in the preview and refused at commit.
- **[Decided 2026-12-26, revised the same day]** The commit is refused with `409`, naming the period, only
  when it would create periods or post entries on or before the end of a `CLOSED` period. Adding older
  history would change the balances that period was closed on. **Built**: once any period is `CLOSED`, no
  earlier period is added (they would come before its end), and a new journal dated on or before the end
  of a `CLOSED` period is refused; a journal already in the ledger with the same date and lines is not
  posted, so it does not count. A later per-year file after a closed earlier year, and an overlapping
  export that repeats unchanged vouchers from a closed period, still import. The preview shows the period
  and opening-journal cases as blockers; it has no file, so for vouchers on or before a closed period's end
  it shows a notice and the commit decides. The first version refused every commit once any period was
  `CLOSED` (see [Problems found in part 3](#problems-found-in-part-3)). Part 3 also refuses to add earlier
  periods while a period is `CLOSING`, because V22 checks date order only when a close starts, so that
  close could otherwise be confirmed before the earlier periods.
- **[Decided 2026-12-26]** The commit approval covers the new periods. Creating them writes the usual
  period events.

### The starting journal

- **[Decided]** An export rarely begins when the society did, so its first date already has balances.
  They are posted as **one balanced journal** on that date, before any other entry. Without it, the
  imported history cannot tie out to the source.
- Member dues are one line per unit, so each member's statement also starts correctly.
- **[Proposed]** If the source's starting balances do not balance, the preview shows the difference and
  the commit is refused. Societix never adds a balancing line of its own.
- **[Decided 2026-12-26]** When the history comes as several files, for example one per year, only the
  earliest file's starting balances are posted. The known gap is fixed: the opening journal's source key is
  `opening` for every import from the same system, so a later file used to conflict instead of being
  compared. **Built in part 3**: a file is the earliest when the society has no other committed import, or
  when its opening journal is already in the ledger with the same date and lines (the same file again).
  Otherwise a Tally file is a later file and posts no opening journal. A ledger sheet states no opening
  balances, so nothing is compared. A file that starts before the history already committed is refused:
  its opening balances would come after an opening journal that is already posted and cannot be removed
  (DNC-03).
- **[Decided 2026-12-26, revised the same day]** A later file's starting balances, summed per mapped
  account, are compared with the ledger on its first date by the account's type, and any difference blocks
  the commit (shown in the preview, per account with its `basis`):
  - **Balance-sheet accounts** (`ASSET`, `LIABILITY`, `EQUITY`) directly against the computed ledger
    balance from every entry before that date.
  - **Income and expense accounts** by their movement since 1 April of that financial year (zero at a year
    start). Tally restarts them at zero each year; Societix keeps them running and posts no closing journal
    (R5.4).
  - **The earlier years' net surplus** (every income and expense account's balance from before that
    1 April) against the source's Profit & Loss / surplus ledger. That ledger is the one whose Tally
    `RESERVEDNAME` is `Profit & Loss A/c`, or, without the attribute, one named `Profit & Loss` or
    `Income & Expenditure` (ignoring case, punctuation, `&`/`and` and a trailing `A/c` or `Account`); the
    preview marks it `profitAndLoss`. It is mapped like any ledger to the society's surplus account, which
    must be an `EQUITY` account; that account is compared with its own balance plus the earlier years' net.
    If the earlier years' net is not zero and the file has no recognised Profit & Loss ledger or it is
    unmapped, or whenever it is mapped to more than one account or to a non-`EQUITY` account, the preview
    says so and the commit is refused.

  The first version compared every account's full balance and so refused real per-year Tally files (see
  [Problems found in part 3](#problems-found-in-part-3)). SOC-202 verification of a later file adds what
  the ledger carries beyond the compared amounts (earlier years' income and expense, and its negation on
  the surplus account) to the source's opening balances, so its running balances still line up.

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
  as source data and listed in the report, not posted. Part 3 lists cancelled vouchers in
  `GET …/skipped-vouchers`; draft and memo vouchers are still not read.
- **[Decided 2026-12-26]** Year-end closing entries in the source are left out (not posted) and listed
  in the import report, because Societix's own period close does that job (R5.4: the retained surplus is
  derived from the ledger). **How they are detected (part 3, `YearEndClosing`):**
  - **Tally:** Tally has no flag of its own for a closing entry. A voucher is one when its voucher type
    name (`VOUCHERTYPENAME`, else the `VCHTYPE` attribute), ignoring case, spaces, hyphens and
    underscores, is `Closing Entry`, `Closing Entries`, `Closing Journal`, `Year End Closing`,
    `Year End Closing Entry`, `Year End Closing Entries`, `Year End Closing Journal` or
    `Year End Journal`. A cancelled voucher is listed as cancelled.
  - **Ledger sheet:** an optional `Year End Closing` column (also `Year-End Closing` or `Closing Entry`):
    `Yes`, `Y`, `True` or `1` marks the voucher, `No`, `N`, `False` or `0` says it is not one, and the rows
    of one voucher must not disagree (a row error). Where every row leaves it blank, or there is no such
    column, the voucher type names above decide.
  - A closing entry is not counted as a voucher, does not make its ledgers required, is not posted and is
    left out of verification on both sides; Tally's stated closing balances are compared without it.

### Which ledgers must be mapped

- **[Decided]** A source ledger with a non-zero balance must be mapped before commit. Keeping it as
  source data is **not** a way to skip a balance.
- **[Decided 2026-12-26]** Full history needs one more rule: a source ledger used by any voucher being
  posted must be mapped too, even if its balance is zero. Otherwise that voucher would be missing a line
  and could not balance. Built in part 2 (`required` in the preview); part 3 leaves vouchers that are not
  posted (cancelled, closing entries) out of it.

### Verifying and closing

- SOC-202 compares each mapped account with the source at the starting date, at every period end the
  source can report, and at the last imported date. **Built** on `fm/soc-202-balance-verification`
  ([API](../../api/imports.md#verification-soc-202-post-apiv1importsidverifications)).
- **[Decided]** The earlier years' periods are then closed with the normal maker-checker steps, in date
  order (confirmed 2026-12-26).
- **[Decided 2026-12-26, built by SOC-202]** Closing is refused until SOC-202 marks the import verified: a
  period that overlaps a committed import's dates cannot start closing or be confirmed closed until the
  import's latest verification run is `VERIFIED` or `ACCEPTED`. A run or an acceptance is published under
  the society's period lock, after the import job's row lock, so it is ordered with every close step.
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

## Problems found in part 3

The first build of part 3 followed the decided rules as first written. Two of them blocked real histories,
and the product owner revised both on 2026-12-26 (the rules above now say what is built):

1. **A later Tally file's income and expenditure ledgers did not match (rule 3, first wording).** Tally
   starts each financial year with income and expenditure ledgers at zero and carries the year's surplus in
   its Profit & Loss (or Income & Expenditure) ledger. Societix posts no closing journal (R5.4), so its
   income and expense accounts keep running across years. Compared by full balance, a real per-year Tally
   file differed on every income and expense account and on the surplus ledger, and its commit was refused.
   That was safe (nothing wrong was posted) but blocked most real per-year Tally histories; the first
   tests' second-year file carried the income ledger's running balance to pass. **Revised:** balance-sheet
   accounts by balance, income and expense accounts by movement since the year start, and the earlier
   years' net surplus against the Profit & Loss ledger mapped to a surplus account. The tests' second-year
   file is now as Tally writes it: income at zero and the surplus in the Profit & Loss ledger.
2. **No import at all once any period was CLOSED (rule 2, first wording).** That also refused a later
   per-year file and an overlapping export whose dates all fell after the closed period, which part 2
   allowed, so a society had to commit every file before it closed its first period. **Revised:** only a
   commit that would create periods or post entries on or before the end of a `CLOSED` period is refused.
   #85's overlapping-export test uses a `CLOSED` period again.
3. **History is imported oldest file first (from rule 3), unchanged.** Once a file is committed, a file
   that starts earlier is refused, because the committed opening journal cannot be removed (DNC-03). A
   society that imports a later year first cannot add the earlier years afterwards. The revised rule 3
   does not change this: it changes how a later file is compared, not which file posts the opening journal.
   With the revised rule 2, the earlier years also cannot be added once any period is `CLOSED`.

## Open questions

1. **How long is retained source data kept?** **Decided by the product owner on 2026-12-25:**
   - The original file and the retained (unmatched) rows are kept for **1 year after the import is
     verified** (SOC-202), then both are deleted automatically.
   - The period is a setting, not a constant, so it can change without a code change.
   - Before deletion, the Secretary or Treasurer can download the file and the retained rows. Societies
     often have to keep vouchers for 5 to 10 years, and this lets them keep their own copy.
   - The import report and the file's SHA-256 stay after deletion. Imported ledger entries are ordinary
     books and are never deleted by this rule.
   - Gate visitor personal data keeps the 30-day limit (SOC-201), whatever this period is.
   - Reason: the files hold residents' personal details, which the DPDP Act says to erase once the
     purpose is served, while the DPDP Rules are reported to require keeping data and logs for at least
     a year (from about May 2027). This rests on summaries of the law: a lawyer must confirm the period
     before launch.
   - No real society's export is imported until Ayush and Shree have also agreed to this rule.
2. How do a member's imported arrears become payable items in SOC-101, SOC-103 and SOC-104? The import
   creates ledger entries, not bills.
3. How should year-end closing journals in the source be handled? Posted as they are, they would zero
   income and expenditure for any date range that contains them (see R5.4 in the periods plan).
   **Decided by the product owner on 2026-12-26:** they are left out and listed in the import report;
   detection is described under [The entries](#the-entries).
4. SOC-200 was sized at 3 points before this decision. It needs a new estimate, and probably a split.
