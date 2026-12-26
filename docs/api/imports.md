# History imports API (SOC-200)

**Status:** Part 2 built on `fm/soc-200-import-jobs` (stacked on #84); SOC-202 verification on
`fm/soc-202-balance-verification`; part 3 (earlier financial years, rules decided 2026-12-26) on
`fm/soc-200-earlier-years`. The plan is [SOC-200-history-import.md](../delivery/tasks/SOC-200-history-import.md).

A society brings its accounting history from Tally or from a ledger sheet. One person uploads the
export and gets a **preview**: counts, the source ledgers to map, and the read errors. They map every
source ledger that matters to a Societix account. A **second reviewer** then commits it, and the
opening balances and vouchers are posted into the ledger.

The society always comes from the verified sign-in token ([request tenancy](request-tenancy.md)).
Another society's job returns `404`. Errors are `application/problem+json`
([conventions](conventions.md#5-errors)).

## Roles

| Endpoint | Roles |
|---|---|
| `POST /api/v1/imports`, `PUT /api/v1/imports/{id}/mappings`, `POST /api/v1/imports/{id}/commit` | `TREASURER` or `SECRETARY` |
| `GET /api/v1/imports/{id}`, `GET .../ledgers`, `GET .../errors`, `GET .../earlier-periods`, `GET .../opening-comparison`, `GET .../skipped-vouchers` | `TREASURER`, `SECRETARY` or `AUDITOR` |
| `POST /api/v1/imports/{id}/verifications`, `POST .../verifications/{runId}/accept` (SOC-202) | `TREASURER` |
| `GET /api/v1/imports/{id}/verifications`, `GET .../verifications/{runId}`, `GET .../{runId}/lines` (SOC-202) | `TREASURER`, `SECRETARY`, `AUDITOR` or `ACCOUNTANT`, the readers of the ledger reports |

## Upload and preview: `POST /api/v1/imports`

`multipart/form-data` with `kind`, `file` and, for a society that keeps earlier years in `MANUAL` mode,
an optional JSON part `periods` (see [Earlier financial years](#earlier-financial-years-soc-200-part-3)):

| Kind | File |
|---|---|
| `TALLY_XML` | A Tally XML export (masters with opening balances, and vouchers) |
| `LEDGER_SHEET` | A ledger sheet, CSV or `.xlsx` (told apart by the zip signature). It has no opening balances. |

The cap is `societix.imports.max-file-bytes` (default 20 MiB). A larger file returns
`413 SOC-413-PAYLOAD-TOO-LARGE`; Spring's multipart limits sit just above it (21 MB, 22 MB per request).

The file is read with the part-1 readers (`com.societix.migration.source`) and **is not stored**.
`202 Accepted` with a `Location` header and the job:

```json
{
  "id": "…", "kind": "TALLY_XML", "status": "PREVIEWED", "version": 0,
  "fileSha256": "64 hex digits", "fileSizeBytes": 2048, "complete": true,
  "counts": {"ledgers": 5, "unmappedRequiredLedgers": 4, "vouchers": 2, "cancelledVouchers": 1,
             "errors": 0, "postedJournals": null, "alreadyPostedJournals": null, "yearEndClosingVouchers": 0},
  "openingBalanceDifferenceMinor": 0, "firstDate": "2026-12-01", "lastDate": "2026-12-02",
  "createdBy": "…", "createdAt": "…", "committedBy": null, "committedAt": null,
  "ledgers": {"items": [ … ], "nextCursor": null},
  "errors": {"items": [{"location": "voucher v-9", "message": "debits and credits differ"}], "nextCursor": null},
  "skippedVouchers": {"items": [{"position": 0, "reason": "CANCELLED", "sourceKey": "v-3", "voucherType": "Payment",
                                  "voucherNumber": "2", "date": "2026-12-02"}], "nextCursor": null},
  "plan": {"openingDate": "2026-12-01", "openingTreatment": "POSTED", "openingDifferences": 0, "createdPeriods": null,
           "earlierPeriods": {"items": [], "nextCursor": null},
           "openingComparison": {"items": [], "nextCursor": null}, "earlierYearsNetMinor": null,
           "blockers": ["A source ledger with a balance or used by a voucher being posted is unmapped"],
           "notices": []}
}
```

- **Ledgers.** One row per source ledger: every Tally master ledger, and every ledger name used by a
  voucher (a sheet's only ledgers). Each item is `sourceLedger`, `openingBalanceMinor` (paise, debit
  positive), `voucherCount` (postable vouchers that use it), `required`, `mapped`, `targetKind`,
  `accountCode`, `unitId`, `billHead` and `profitAndLoss` (the ledger that carries the accumulated surplus,
  see [Several files](#earlier-financial-years-soc-200-part-3)). A ledger is **required** when it has a
  non-zero opening balance or any postable voucher, even when its balance is zero (decided 2026-12-26).
- **Errors** carry a location and a message only. The readers never quote narration or field values,
  which may hold residents' personal data.
- **Counts.** `vouchers` counts postable vouchers; cancelled ones and year-end closing entries are counted
  apart (`cancelledVouchers`, `yearEndClosingVouchers`), listed in `skippedVouchers` and never posted.
- **Plan** is what the commit would do now; see [Earlier financial years](#earlier-financial-years-soc-200-part-3).
  `blockers` lists every reason the commit would be refused now, in words; it is empty once committed.
  `notices` lists what only the commit can check, because the preview has no file: today, that vouchers
  dated on or before the end of a `CLOSED` period are accepted only if each is already in the ledger
  unchanged.
  `complete: false` means reading stopped early (a malformed file or a limit); such a job can never be
  committed.
- The status is always `PREVIEWED` here: the job is created and read in the same request. `202` keeps
  the contract for the later asynchronous reading of large files from the file service.

## Preview: `GET /api/v1/imports/{id}`

The same body, with the first page of ledgers (by name, byte order), errors and skipped vouchers (in file
order), earlier periods (by date) and opening comparison lines (by account code). `limit` (1 to 100,
default 50) sizes every page. `openingDate`, as the commit would take it, previews a commit on that date.
Further pages:

- `GET /api/v1/imports/{id}/ledgers?cursor=&limit=` → `{items, nextCursor}`
- `GET /api/v1/imports/{id}/errors?cursor=&limit=` → `{items, nextCursor}`
- `GET /api/v1/imports/{id}/skipped-vouchers?cursor=&limit=` → `{items, nextCursor}`
- `GET /api/v1/imports/{id}/earlier-periods?openingDate=&cursor=&limit=` → `{items, nextCursor}`
- `GET /api/v1/imports/{id}/opening-comparison?openingDate=&cursor=&limit=` → `{items, nextCursor}`

Cursors are opaque; a cursor the server did not issue is `400 SOC-400-VALIDATION`.

## Mapping: `PUT /api/v1/imports/{id}/mappings`

Replaces the job's whole mapping; a ledger left out is unmapped.

```json
{"expectedVersion": 0, "mappings": [
  {"sourceLedger": "Bank", "targetKind": "ACCOUNT", "accountCode": "1000"},
  {"sourceLedger": "A-101", "targetKind": "UNIT", "accountCode": "1200", "unitId": "…"},
  {"sourceLedger": "Maintenance Charges", "targetKind": "BILL_HEAD", "accountCode": "4000", "billHead": "Maintenance"}
]}
```

- Every target names the **ledger account the commit posts to**, an active account of the society.
- `UNIT` also records the society unit, and `BILL_HEAD` a bill head name. Both are recorded for the
  member-dues work (SOC-101); there is no bill head table yet, so `billHead` is placeholder text.
  Posting uses `accountCode` in every case.
- `200` with the job; `version` goes up by one.
- `400 SOC-400-VALIDATION-IMPORT`: a ledger not in the job, a ledger listed twice, a missing
  `unitId` or `billHead` (or one given for another kind), an unknown unit or an inactive account.
- `409 SOC-409-STALE-VERSION`: `expectedVersion` is not the job's version.
- `409 SOC-409-INVALID-TRANSITION-IMPORT`: the job is no longer `PREVIEWED`.

## Commit: `POST /api/v1/imports/{id}/commit`

`multipart/form-data` with `expectedVersion`, the **same `file` again**, and an optional `openingDate`.

**Why the file again.** The original file is not stored until the private file service (SOC-52, #69)
exists, and the job keeps only its counts, ledgers and errors, not the raw rows. So the commit needs the
vouchers again. The server computes the SHA-256 of the uploaded file and refuses it unless it equals
the job's `fileSha256`. What is committed is then byte for byte the file that was previewed and
mapped, read by the same reader. Once the file service exists, the commit will read the stored file
and stop taking one.

Refused, in this order, with nothing posted:

| Status and code | When |
|---|---|
| `404 SOC-404-NOT-FOUND-IMPORT` | No such job in the caller's society |
| `409 SOC-409-STALE-VERSION` | `expectedVersion` is not the job's version |
| `409 SOC-409-INVALID-TRANSITION-IMPORT` | The job is not `PREVIEWED` (for example already `COMMITTED`) |
| `409 SOC-409-MAKER-CHECKER` | The caller created the job. Both kinds are financial, so a different `TREASURER` or `SECRETARY` commits it. |
| `409 SOC-409-CONFLICT-IMPORT` | The file's SHA-256 differs from the job's |
| `409 SOC-409-CONFLICT-IMPORT` | The job has read errors or is incomplete |
| `409 SOC-409-CONFLICT-IMPORT` | The opening balances do not balance (Societix never adds a balancing line) |
| `409 SOC-409-CONFLICT-IMPORT` | A required ledger (non-zero balance, or used by a voucher being posted even with a zero balance) is unmapped |
| `409 SOC-409-CONFLICT-IMPORT` | A mapped account is no longer active |
| `400 SOC-400-VALIDATION-IMPORT` | `openingDate` is after the first voucher, or missing when there are opening balances but no vouchers |
| `409 SOC-409-CONFLICT-IMPORT` | The file starts before a history that is already committed (history is imported oldest file first) |
| `409 SOC-409-CONFLICT-IMPORT` | A later file's earlier years' surplus cannot be compared: the ledger's income and expense accounts hold a net from before its financial year and the file has no recognised Profit & Loss ledger, or it is unmapped, mapped to more than one account, or mapped to an account that is not `EQUITY` |
| `409 SOC-409-CONFLICT-IMPORT` | A later file's opening balances differ from the ledger on its opening date (rule 3); the detail names up to five accounts with both amounts |
| `409 SOC-409-CONFLICT-IMPORT` | The earlier periods cannot be added: manual ranges leave a gap or overlap or are missing, ranges were listed for a generated year, a generated year cannot join up with the earliest period, a period is `CLOSING`, or the society has no period at all |
| `409 SOC-409-CONFLICT-IMPORT` | The commit would add earlier periods while any period is `CLOSED`; they would come before its end. The detail names the earliest `CLOSED` period (decided 2026-12-26) |
| `409 SOC-409-CONFLICT-IMPORT` | A new journal (one not already in the ledger with the same date and lines) is dated on or before the end of a `CLOSED` period. The detail names that period and the date (decided 2026-12-26) |
| `409 SOC-409-CONFLICT-IMPORT` | A new journal's date that no `OPEN` accounting period accepts, after the earlier periods are added. A journal already posted with the same date and lines needs no open period, so an export that repeats unchanged vouchers from a closing or closed period still imports its new ones. Imports never move an entry to the current period (R7.5 does not apply). |
| `409 SOC-409-CONFLICT-IMPORT` | A source key that was posted before with different content (never overwritten; a correction is a reversal) |

What it does, in one transaction: it adds the [earlier financial years' periods](#earlier-financial-years-soc-200-part-3)
the history needs, then posts, as `ORDINARY` ledger transactions with `source_type` `IMPORT_TALLY` or
`IMPORT_SHEET`:

1. **The opening balances as one balanced journal** on `openingDate`, or else the first voucher's date,
   one line per ledger with a balance, on its mapped account, **only for the earliest file** of the
   society's history. Its source key is `opening`, so a society has at most one opening journal per source
   system. A later file posts none: its opening balances are compared instead (decided 2026-12-26).
2. **Each voucher** on its own date, one line per non-zero source line, with the description
   `Imported <type> <number>`. Narration is not posted, because it may hold residents' personal data.
   Cancelled vouchers and year-end closing entries are not posted.

Each journal's idempotency key is `import:<source_type>:<source key>` (the Tally GUID or REMOTEID, or a
sheet's `sheet:<type>|<number>|<date>`). Posting a key that is already in the ledger with the same date
and lines posts nothing and counts it in `alreadyPostedJournals`, so a retried or repeated import never
posts twice. Such a journal is matched before the open-period check, so it may lie in a period that has
closed since; only the new journals need an `OPEN` period.

`200` with the job: `status` `COMMITTED`, `committedBy`, `committedAt`, `counts.postedJournals`,
`counts.alreadyPostedJournals`, and `plan` with what the commit did: `openingTreatment`, `openingDate`,
`createdPeriods` and the created periods (with their `periodId`) in `earlierPeriods`. The commit is in the
audit chain as `IMPORT_COMMITTED`.

## Earlier financial years (SOC-200 part 3)

Rules decided by the product owner on 2026-12-26.

**Periods.** Onboarding creates only the current financial year. The commit adds the periods from 1 April
of the financial year that holds the history's first date (the opening date) to the day before the
society's earliest period, with no gap or overlap, each inside one financial year, in the society's own
mode for that year: `MONTHLY` and `ANNUAL` years are generated as onboarding generates them, and `MANUAL`
years take the ranges listed with the upload:

```
periods: [{"startsOn": "2024-04-01", "endsOn": "2024-09-30"}, {"startsOn": "2024-10-01", "endsOn": "2025-03-31"}]
```

The ranges must be in date order, not overlap and each stay inside one financial year (`400` otherwise);
whether they cover the manual years exactly is checked against the society's periods at preview and
commit. This is the one exception to the rule that a new period follows the latest one (R8.2). The commit
approval covers them: each gets a `PERIOD_CREATED` event by the committer, naming the import, and each
financial year a `treasury.period.created` outbox event with `importJobId`. Before the commit,
`earlierPeriods` lists `{startsOn, endsOn, mode, periodId: null}` for each period it would add; after it,
the periods it added. A file whose dates are all inside the existing periods adds none.

**Closed periods.** A commit is refused (`409`, naming the period) only when it would create periods or
post entries on or before the end of a `CLOSED` period, because that would change the balances the period
was closed on (decided 2026-12-26). So once any period is `CLOSED`, no earlier period is added; a new
journal dated on or before the end of a `CLOSED` period is refused; and everything else still imports: a
later per-year file whose dates all come after the closed periods, and an overlapping export that repeats
unchanged vouchers from a closed period (they are already in the ledger, so nothing is posted for them).
The preview shows the first two as `blockers` where it can tell (earlier periods, and the earliest file's
opening journal), and, since it has no file to tell which vouchers are already posted, a `notices` line
when the file's first date is on or before the end of a `CLOSED` period. While a period is `CLOSING`, no
earlier period is added, so periods still close in date order. The earlier periods are then closed with the usual
maker-checker steps, in date order, and only once the import is verified or its differences accepted
(SOC-202).

**Several files.** Only the earliest file's opening balances are posted. A file is the earliest when the
society has no other committed import, or its opening journal is already in the ledger with the same date
and lines (the same file again). A later Tally file posts no opening journal; `openingTreatment` is
`COMPARED`, and `openingComparison` lists, per account, its opening balances summed through its mapping
against the ledger on its opening date. Tally starts each financial year with its income and expenditure
ledgers at zero and carries the earlier years' net result in its Profit & Loss ledger, while Societix keeps
income and expense accounts running and posts no closing journal (R5.4). So each account is compared by
its type in the society's ledger (`basis`, decided 2026-12-26):

| `basis` | Account | Ledger amount compared |
|---|---|---|
| `BALANCE` | `ASSET`, `LIABILITY`, `EQUITY` | the balance from every entry before the opening date |
| `MOVEMENT_SINCE_YEAR_START` | `INCOME`, `EXPENSE` | the movement from 1 April of the opening date's financial year to the day before the opening date (zero at a year start) |
| `BALANCE_WITH_EARLIER_YEARS_NET` | the surplus account | its balance before the opening date plus `earlierYearsNetMinor`: every income and expense account's balance from entries before that 1 April |

```json
{"accountCode": "IMP-BANK", "basis": "BALANCE", "sourceBalanceMinor": 160000, "ledgerBalanceMinor": 150000,
 "differenceMinor": -10000}
```

**The Profit & Loss ledger and the surplus account.** The Tally reader marks one ledger as the Profit &
Loss ledger (`profitAndLoss: true`): the ledger whose `RESERVEDNAME` attribute is Tally's reserved
`Profit & Loss A/c`, or, without that attribute, a ledger named `Profit & Loss` or `Income & Expenditure`
(ignoring case and punctuation, `&` or `and`, and a trailing `A/c` or `Account`), as societies often rename
it. It is mapped like any ledger, `ACCOUNT` to the society's **surplus account**, which must be an
`EQUITY` account. A later file's preview says so, and the commit is refused, when the ledger's
`earlierYearsNetMinor` is not zero and the file has no recognised Profit & Loss ledger or it is unmapped,
or whenever it is mapped to more than one account or to an account that is not `EQUITY`. The amounts the
three bases move between income and expense and the surplus account cancel out, so the compared amounts
balance whenever the ledger does. `plan.earlierYearsNetMinor` is debit positive (a surplus is negative), and
null for a file that is not compared.

Every account with either amount has a line. Any non-zero `differenceMinor` blocks the commit. A ledger
sheet states no opening balances, so its treatment is `NONE` and nothing is compared. A file that starts
before the history already committed is refused, because that history's opening journal cannot be
removed (history is imported oldest file first; rule 3's bases do not change that).

**Year-end closing entries** are left out and listed in `skippedVouchers` with `reason`
`YEAR_END_CLOSING` (cancelled vouchers with `CANCELLED`): source key, type, number and date, never
narration or amounts. Tally marks them by voucher type name (`Closing Entry`, `Year End Closing` and the
others listed in the [plan](../delivery/tasks/SOC-200-history-import.md#the-entries)); a ledger sheet by
an optional `Year End Closing` column (`Yes`/`No`), else by the same type names.

**One transaction, not `JobRuns`.** The commit runs in the request and in one database transaction:
every journal and the job's new status commit together or not at all. `JobRuns` (SOC-23) claims
occurrences of recurring background jobs and retries them; a commit is one reviewer's command whose
result they wait for, and the job's row lock (`SELECT … FOR UPDATE`) already serialises two commits of
the same job. `COMMITTING` and `FAILED` are reserved for an asynchronous commit of very large files, when
the file service can hand the job a stored file.

## Storage and retention

Nothing of the file is kept but its SHA-256, its size, the counts, the source ledger names with their
balances and mappings, and the error locations and messages. The original file and the unmapped
source data are kept once the private file service exists (SOC-52, #69), for 1 year after verification
as a setting (decided 2026-12-25).

## Verification (SOC-202): `POST /api/v1/imports/{id}/verifications`

Built on `fm/soc-202-balance-verification`, stacked on this branch. After the commit, the treasurer
checks the imported history against the source. A run compares, **per mapped account**, the source's
totals with the ledger's, and stores one line per account and checkpoint. Every line is kept, whatever
its status: a discrepancy is never dropped or hidden.

`multipart/form-data` with the **same `file` again** (refused with `409 SOC-409-CONFLICT-IMPORT` unless
its SHA-256 is the job's) and an `Idempotency-Key` header. The same key and file replay the first answer
with `Idempotent-Replayed: true`; the same key with another file is `409 SOC-409-IDEMPOTENCY-CONFLICT`.
Only a `COMMITTED` job is verified (`409 SOC-409-INVALID-TRANSITION-IMPORT` otherwise). Runs can be
repeated at any time; each one is a new, numbered run, and the **latest run** decides whether the import
counts as verified.

`201 Created` with a `Location` header and the run:

```json
{
  "id": "…", "importId": "…", "runNumber": 1, "status": "MISMATCHED", "version": 0, "latest": true,
  "fileSha256": "…", "openingDate": "2026-12-01", "lastDate": "2026-12-02", "runOn": "2026-12-26",
  "counts": {"lines": 12, "matched": 11, "mismatched": 1, "unverifiable": 0},
  "createdBy": "…", "createdAt": "…", "acceptance": null
}
```

**What is compared.** Source ledgers are summed per account through the job's mapping (several ledgers
may map to one account). Amounts are paise, **debit positive**.

| Checkpoint | Date | Source | Ledger |
|---|---|---|---|
| `OPENING` | the import's opening date (its opening journal's, or a later file's compared date), else the first voucher's | the opening balances; for a later file, plus what the ledger carries beyond its compared amounts (below) | every entry before that date plus the import's opening journal. A later file posted none, so its line compares balances only |
| `PERIOD_END` | every accounting period end between the opening and last dates | opening plus vouchers to that date; debits and credits since the previous checkpoint | every entry to that date; debits and credits since the previous checkpoint, without the opening journal |
| `LAST_DATE` | the last imported date, when no period ends on it | as above | as above |
| `STATED_CLOSING` | the last imported date, when the file states closing balances | Tally's own `CLOSINGBALANCE` per ledger (a ledger record without one states zero) | the balance on that date |

**A later file's carried amounts.** Its opening balances were compared by basis (rule 3), so its source's
running balances would differ from the ledger's on every income and expense account and on the surplus
account. Before comparing, verification adds to the source's opening balance what the ledger holds before
the opening date beyond the compared amount: an income or expense account's balance from before the
financial year, and, on the surplus account, the negated `earlierYearsNetMinor`. These amounts cancel out,
and every later checkpoint then compares running balances as for any import.

A line is `MATCHED` only when debits, credits and balance all agree (`STATED_CLOSING` compares the
balance), so entries that cancel each other out inside a period still show. Otherwise it is
`MISMATCHED` with `differenceMinor` (ledger balance less source balance) and a `reason`, or
`UNVERIFIABLE` when one side cannot be read:

| Reason | Status | Meaning |
|---|---|---|
| `AMOUNTS_DIFFER` | `MISMATCHED` | The totals differ |
| `OTHER_LEDGER_ENTRIES` | `MISMATCHED` | Entries the import did not post (pre-existing, or later Societix work on that account) explain the difference; `otherBalanceMinor` is their balance |
| `NOT_IN_SOURCE` | `MISMATCHED` | A journal of this import posts to an account that no mapped source ledger names |
| `ACCOUNT_NOT_IN_LEDGER` | `UNVERIFIABLE` | A mapped account code is not a ledger account of the society |
| `UNMAPPED_SOURCE_LEDGER` | `UNVERIFIABLE` | A source ledger with amounts (or a non-zero stated closing balance) has no mapping |
| `STATED_CLOSING_INCOMPLETE` | `UNVERIFIABLE` | A ledger mapped to the account is used by vouchers but has no master record, so the file states no closing balance for it |

The run is `VERIFIED` when every line matched, else `MISMATCHED`. The database refuses a run whose
counts differ from its lines, a `VERIFIED` run with any other line, and any change to a line.

**Reading.** `GET /api/v1/imports/{id}/verifications?cursor=&limit=` lists runs, newest first, as
`{items, nextCursor}`; `GET …/verifications/{runId}` reads one; `GET …/{runId}/lines?status=&cursor=&limit=`
pages its lines in order (`status` filters, for example `MISMATCHED`). A line:

```json
{"position": 11, "checkpoint": "STATED_CLOSING", "fromDate": null, "asOfDate": "2026-12-02",
 "accountCode": "1200", "sourceLedger": null,
 "source": {"debitMinor": null, "creditMinor": null, "balanceMinor": -10000},
 "ledger": {"debitMinor": null, "creditMinor": null, "balanceMinor": -20000},
 "otherBalanceMinor": 0, "differenceMinor": -10000, "status": "MISMATCHED", "reason": "AMOUNTS_DIFFER"}
```

### Accepting differences: `POST /api/v1/imports/{id}/verifications/{runId}/accept`

`{"expectedVersion": 0, "reason": "…"}` (1 to 1000 characters) with an `Idempotency-Key`. A treasurer
records why the latest run's differences are accepted; the run becomes `ACCEPTED` with `acceptance`
(who, when, why) and `version` goes up by one. The lines do not change: acceptance explains a
discrepancy, it never removes one. The run and every acceptance are in the audit chain
(`IMPORT_VERIFICATION_RECORDED`, `IMPORT_MISMATCH_ACCEPTED`).

| Status and code | When |
|---|---|
| `409 SOC-409-STALE-VERSION` | `expectedVersion` is not the run's version |
| `409 SOC-409-CONFLICT-IMPORT` | A later run exists |
| `409 SOC-409-INVALID-TRANSITION-IMPORT` | The run is `VERIFIED` (nothing to accept) or already `ACCEPTED` |

### Closing the imported periods

An import counts as verified when its latest run is `VERIFIED` or `ACCEPTED`. Until then, an accounting
period that overlaps its dates (opening date to last imported date) **cannot start closing or be
confirmed closed**: `409 SOC-409-CONFLICT-ACCOUNTING-PERIOD` naming the import. The treasury close asks a
`PeriodCloseGuard` that the migration module implements, so treasury does not depend on migration.

Verification leaves out what the import did not post (cancelled vouchers and year-end closing entries)
on both sides, and compares Tally's stated closing balances without the closing entries.

A run and an acceptance are published in the same order as close steps. Every close step (start,
confirm, reject) takes the society's period lock, then the period row, and then reads the latest run.
Publishing a run or an acceptance locks the import job, compares the file with the ledger, and then
takes the same society lock (treasury's `PeriodCloseLock`) before it writes. Lock order:
**import job → society period lock → accounting period row / verification run row**. The close's guard
only reads, so nothing waits for an import job while holding the period lock, and the two cannot deadlock.
When both happen at once:

- **The run is published first.** The close waits for it, then reads it as the latest run: a
  `MISMATCHED` run keeps the period `CLOSING` (`409 SOC-409-CONFLICT-ACCOUNTING-PERIOD`).
- **The close step runs first.** The run waits for the close to commit and is then recorded as the
  latest run. The period stays `CLOSED`, because it closed against the run that was latest until then;
  the new `MISMATCHED` run holds every later close of those periods (such as closing again after a
  reopen) until it is accepted or a newer run is `VERIFIED`.

## Not built yet

Cancelling a job, units and members kinds, and retained source data.
