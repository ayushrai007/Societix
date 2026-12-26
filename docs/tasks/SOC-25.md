# SOC-25 — Asynchronous report runs with expiring downloads

Merge state: **Open**, not merged. API: [report runs](../api/report-runs.md); the reports are in the
[report catalogue](../api/reports.md).

## What was built

- `V57__create_report_run.sql`: `report_run` with forced tenant RLS and a guard that lets a run
  only move forward.
- `platform.reports`: the `ReportDefinition` interface a module implements to make a report
  runnable, `ReportRuns` (request, status, download, the worker's work), `ReportRunWorker` (outbox
  handler), `ReportRenderer` (CSV and XLSX) and `ReportRunController`.
- `treasury`: `LedgerReportExports`, nine `ReportDefinition` beans over the existing report
  services. No report logic was duplicated.
- `platform.files`: `StoredFiles.store(...)`, a server-side writer for files Societix produces, and
  `ObjectStorage.write(...)` behind it.
- One outbox event, `platform.report-run.requested`.

## Decisions (Shree, 26 Dec 2026)

| Question | Decision |
|---|---|
| Which reports | All nine built ledger reports: trial balance, income and expenditure, balance sheet, general ledger, cash book, bank book, day book, TDS payable, GST summary |
| File format | CSV and XLSX |
| Who sees a run | Only its requester; the role is still checked again at download |

## Changes from the starting design

| Starting design | Built | Reason |
|---|---|---|
| No `format` column | `format` (`CSV`, `XLSX`) | Two formats were chosen |
| `as_of` fixed at request | `as_of` set once, when the file is ready, to the moment the data was read | The existing report services read "now"; stamping the request time would print a time the data does not match |
| `requested_by` only | Unchanged; the requester check compares memberships | — |
| No timestamps | `created_at`, `finished_at` | To show how long a run took |
| Execution unspecified | The outbox: the request writes `platform.report-run.requested` in the same transaction, and a handler prepares the file | The daily job scheduler is too slow for this, and the outbox already gives retries without a second write path (ADR-0008) |
| `EXPIRED` "when its file is purged" | Marked when the run is next read after `expires_at`; the file itself is purged by the existing file retention job | No second cross-society job is needed, and the two times are the same value |

## Acceptance criteria

`ReportRunIT` and `ReportRendererTest`.

| Criterion | Test |
|---|---|
| `POST /api/v1/report-runs` returns 202 with a status link; repeating with the same Idempotency-Key returns the same run | `ReportRunIT.aRunIsAcceptedAtOnceAndTheSameKeyReturnsTheSameRun` |
| `GET /api/v1/report-runs/{id}/download` rechecks the caller's role and returns a short-lived grant; every download is logged | `ReportRunIT.theFileIsPreparedInTheBackgroundAndOnlyItsRequesterDownloadsItWithTheRoleCheckedAgain`, `ReportRunIT.aRunIsHiddenFromOtherMembersAndTheRoleIsCheckedAgainstTheReportAtDownload` |
| CSV cells starting with `=`, `+`, `-` or `@` are prefixed so spreadsheets do not evaluate them | `ReportRendererTest.textThatASpreadsheetCouldRunGetsAnApostrophe`, `ReportRendererTest.csvStartsWithTheStampRowAndKeepsNumbersAsNumbers`, `ReportRunIT.ledgerTextThatLooksLikeAFormulaIsPrefixedInBothFormats` |
| Every export carries a header row with society name, as-of time and requester | `ReportRendererTest.csvStartsWithTheStampRowAndKeepsNumbersAsNumbers`, `ReportRendererTest.xlsxHasTheSameRowsWithTextCellsNeverFormulas`, `ReportRunIT.everyLedgerReportRunsInBothFormats` |
| Expired files are purged | `ReportRunIT.anExpiredFileIsPurgedAndItsRunBecomesExpired` |
| Idempotency (mandatory) | Request: replay under the same key. Worker: a redelivered event prepares nothing again. Both in the tests above |
| Tenancy isolation (mandatory for the new table) | `ReportRunIT.anotherSocietyCannotReadOrWriteAReportRun` |

Also covered: a run whose parameters cannot be run fails without a file
(`aRunWhoseParametersCannotBeRunFailsWithoutAFile`).

## Known limits

- **About a minute per attempt.** The file is prepared inside the outbox worker's transaction,
  which times out after 60 seconds. A report that takes longer fails after three attempts. A
  dedicated worker would lift this.
- **The retry path is not tested end to end.** The tests cover success, a redelivered event and a
  permanent failure, not a transient failure followed by a successful retry.
- **The report is built in memory**, up to the 50 MiB file limit.
- **Negative numbers are not prefixed.** The rule is applied to text cells. A number the report
  produced stays a number, or totals could not be summed in a spreadsheet.
- **Amounts are paise**, as in the API, not rupees.
- **Some parameters are checked only when the run starts**, such as whether the account exists or
  the range is within 366 days. The run then ends `FAILED` with `INVALID_PARAMETERS`.
- **TDS payable includes vendor PANs**, as its endpoint does. The file is limited to the same roles.
- **A stored object can be orphaned.** If the worker's transaction rolls back after the bytes are
  written, the object stays in storage with no row. It has no name and no link reaches it.
- **The endpoint's role list is fixed in code.** A report for a role outside Treasurer, Secretary,
  Auditor and Accountant needs `ReportRunController` widened.
- **No list of runs**, and no PDF.
