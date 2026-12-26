# History imports API (SOC-200)

**Status:** Part 2 built on `fm/soc-200-import-jobs` (stacked on #84). The plan is
[SOC-200-history-import.md](../delivery/tasks/SOC-200-history-import.md).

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
| `GET /api/v1/imports/{id}`, `GET .../ledgers`, `GET .../errors` | `TREASURER`, `SECRETARY` or `AUDITOR` |
| `POST /api/v1/imports/{id}/verifications`, `POST .../verifications/{runId}/accept` (SOC-202) | `TREASURER` |
| `GET /api/v1/imports/{id}/verifications`, `GET .../verifications/{runId}`, `GET .../{runId}/lines` (SOC-202) | `TREASURER`, `SECRETARY`, `AUDITOR` or `ACCOUNTANT`, the readers of the ledger reports |

## Upload and preview: `POST /api/v1/imports`

`multipart/form-data` with `kind` and `file`:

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
             "errors": 0, "postedJournals": null, "alreadyPostedJournals": null},
  "openingBalanceDifferenceMinor": 0, "firstDate": "2026-12-01", "lastDate": "2026-12-02",
  "createdBy": "…", "createdAt": "…", "committedBy": null, "committedAt": null,
  "ledgers": {"items": [ … ], "nextCursor": null},
  "errors": {"items": [{"location": "voucher v-9", "message": "debits and credits differ"}], "nextCursor": null}
}
```

- **Ledgers.** One row per source ledger: every Tally master ledger, and every ledger name used by a
  voucher (a sheet's only ledgers). Each item is `sourceLedger`, `openingBalanceMinor` (paise, debit
  positive), `voucherCount` (postable vouchers that use it), `required`, `mapped`, `targetKind`,
  `accountCode`, `unitId`, `billHead`. A ledger is **required** when it has a non-zero opening balance
  or any postable voucher.
- **Errors** carry a location and a message only. The readers never quote narration or field values,
  which may hold residents' personal data.
- **Counts.** `vouchers` counts postable vouchers; cancelled ones are counted apart and never posted.
  `complete: false` means reading stopped early (a malformed file or a limit); such a job can never be
  committed.
- The status is always `PREVIEWED` here: the job is created and read in the same request. `202` keeps
  the contract for the later asynchronous reading of large files from the file service.

## Preview: `GET /api/v1/imports/{id}`

The same body, with the first page of ledgers (by name, byte order) and errors (in file order).
`limit` (1 to 100, default 50) sizes both pages. Further pages:

- `GET /api/v1/imports/{id}/ledgers?cursor=&limit=` → `{items, nextCursor}`
- `GET /api/v1/imports/{id}/errors?cursor=&limit=` → `{items, nextCursor}`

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
| `409 SOC-409-CONFLICT-IMPORT` | A required ledger (non-zero balance, or used by a voucher) is unmapped |
| `409 SOC-409-CONFLICT-IMPORT` | A mapped account is no longer active |
| `400 SOC-400-VALIDATION-IMPORT` | `openingDate` is after the first voucher, or missing when there are opening balances but no vouchers |
| `409 SOC-409-CONFLICT-IMPORT` | The society has a parallel run (SOC-203) and a new journal is dated after its cut-over date: after it the old system's entries are compared, never imported ([parallel-runs.md](parallel-runs.md)) |
| `409 SOC-409-CONFLICT-IMPORT` | A new journal's date that no `OPEN` accounting period accepts. A journal already posted with the same date and lines needs no open period, so an export that repeats unchanged vouchers from a closed period still imports its new ones. Imports never move an entry to the current period (R7.5 does not apply); creating earlier financial years' periods is a later part. |
| `409 SOC-409-CONFLICT-IMPORT` | A source key that was posted before with different content (never overwritten; a correction is a reversal) |

What it posts, as `ORDINARY` ledger transactions with `source_type` `IMPORT_TALLY` or `IMPORT_SHEET`:

1. **The opening balances as one balanced journal** on `openingDate`, or else the first voucher's date,
   one line per ledger with a balance, on its mapped account. Its source key is `opening`, so a society
   has at most one opening journal per source system: a later file with other opening balances is a
   conflict (comparing later files' opening balances is a later part).
2. **Each voucher** on its own date, one line per non-zero source line, with the description
   `Imported <type> <number>`. Narration is not posted, because it may hold residents' personal data.
   Cancelled vouchers are not posted.

Each journal's idempotency key is `import:<source_type>:<source key>` (the Tally GUID or REMOTEID, or a
sheet's `sheet:<type>|<number>|<date>`). Posting a key that is already in the ledger with the same date
and lines posts nothing and counts it in `alreadyPostedJournals`, so a retried or repeated import never
posts twice. Such a journal is matched before the open-period check, so it may lie in a period that has
closed since; only the new journals need an `OPEN` period.

`200` with the job: `status` `COMMITTED`, `committedBy`, `committedAt`, `counts.postedJournals` and
`counts.alreadyPostedJournals`.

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
| `OPENING` | the opening journal's date, else the first voucher's | the opening balances | every entry before that date plus the import's opening journal |
| `PERIOD_END` | every accounting period end between the opening and last dates | opening plus vouchers to that date; debits and credits since the previous checkpoint | every entry to that date; debits and credits since the previous checkpoint, without the opening journal |
| `LAST_DATE` | the last imported date, when no period ends on it | as above | as above |
| `STATED_CLOSING` | the last imported date, when the file states closing balances | Tally's own `CLOSINGBALANCE` per ledger (a ledger record without one states zero) | the balance on that date |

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

Creating earlier financial years' periods through the import, comparing a later file's opening
balances, cancelling a job, units and members kinds, and retained source data.
