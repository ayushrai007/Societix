# Report runs API

A report run prepares a report in the background as a file. You ask for it, get a status link at
once, and download the file when it is ready. SOC-25, review item RPT-01. The reports and their
roles are in the [report catalogue](reports.md).

Use a report run when you need a file (CSV or XLSX), or when a report covers a range too large to
answer in one request. The reports' own endpoints still answer on screen as before.

## Rules

- **What was asked for never changes.** The report type, format and parameters are fixed when the
  run is requested.
- **One snapshot.** The whole file is read from one consistent view of the ledger. `asOf` is the
  moment of that view, and it is printed in the file.
- **Only the requester.** A run is visible to the member who requested it. Anyone else gets `404`.
- **The role is checked twice.** The caller must hold a role the report allows when requesting, and
  again at every download, because a role can change in between.
- **Downloads go through the run.** There is no permanent link. Each download answers a link valid
  for five minutes.
- **Everything is logged.** A request writes an `EXPORT` row to the [access log](access-log.md),
  and each download link a `DOWNLOAD` row.
- **Files expire.** A file is kept for seven days, then purged, and its run becomes `EXPIRED`.
- **No third parties (DNC-07).** A file is never emailed or sent anywhere; it is only downloaded
  by its requester.
- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)).

## Run states

```mermaid
stateDiagram-v2
    [*] --> QUEUED: requested
    QUEUED --> RUNNING: worker starts
    RUNNING --> READY: file stored
    RUNNING --> FAILED: cannot be produced
    READY --> EXPIRED: file purged after 7 days
    READY --> [*]
    FAILED --> [*]
    EXPIRED --> [*]
```

The `report_run` row is the queue entry. A dedicated scheduler processes reports separately
from the notification and event outbox, under its own distributed lock. A transient failure or
interrupted attempt can be retried after its delay. After three attempts the run is `FAILED`.
Invalid parameters and oversized files fail on the first attempt.

| `errorCode` | Meaning |
|---|---|
| `INVALID_PARAMETERS` | The parameters cannot be run: an unknown account, or a range longer than the report allows |
| `TOO_LARGE` | The file exceeds 50 MiB, or an XLSX exceeds 100 MiB after expansion or the Excel worksheet row limit. Ask for a shorter range or use CSV |
| `GENERATION_FAILED` | The report could not be prepared after three attempts |
| `UNKNOWN_REPORT` | The report type is no longer available |

## Endpoints

Errors use `application/problem+json`. The endpoints are open to `TREASURER`, `SECRETARY`,
`AUDITOR` and `ACCOUNTANT`; each report then allows only its own roles.

| Method | Path | Result |
|---|---|---|
| `POST` | `/api/v1/report-runs` | `202` and the run, `QUEUED`. Needs `Idempotency-Key` |
| `GET` | `/api/v1/report-runs/types` | `{items}`: the report types the caller's roles may run |
| `GET` | `/api/v1/report-runs/{id}` | The run and its status |
| `GET` | `/api/v1/report-runs/{id}/download` | `{url, expiresAt}`: a link valid for five minutes |

### Request a run

```json
{
  "reportType": "GENERAL_LEDGER",
  "format": "CSV",
  "parameters": { "accountCode": "1000", "from": "2026-04-01", "to": "2027-03-31" }
}
```

- `reportType` is one of the types in the [report catalogue](reports.md#report-runs-reports-as-files-soc-25).
- `format` is `CSV` or `XLSX`.
- `parameters` are the report's own, as text. A missing, unknown or malformed parameter answers
  `400 SOC-400-VALIDATION`. Dates are `yyyy-MM-dd`.
- A role the report does not allow answers `403`.
- Repeating the request with the same `Idempotency-Key` returns the same run, with
  `Idempotent-Replayed: true`, and starts nothing new. The key with a different request answers
  `409 SOC-409-IDEMPOTENCY-CONFLICT`.

The answer is `202 Accepted` with a `Location` header and:

```json
{
  "id": "…",
  "reportType": "GENERAL_LEDGER",
  "format": "CSV",
  "parameters": { "accountCode": "1000", "from": "2026-04-01", "to": "2027-03-31" },
  "status": "QUEUED",
  "attempt": 0,
  "asOf": null,
  "createdAt": "2026-12-26T10:15:00Z",
  "finishedAt": null,
  "expiresAt": null,
  "fileSha256": null,
  "errorCode": null,
  "statusLink": "/api/v1/report-runs/…",
  "downloadLink": null
}
```

### Status

`GET /api/v1/report-runs/{id}` returns the same shape. Poll it until `status` is `READY` or
`FAILED`. When `READY`, `asOf`, `expiresAt`, `fileSha256` and `downloadLink` are filled.

### Download

`GET /api/v1/report-runs/{id}/download` answers `{ "url": "…", "expiresAt": "…" }`. Fetch the URL
within five minutes. A run that is not `READY` answers `409`: it is still being prepared, it
failed, or its file has expired. Run the report again for a fresh file.

## What the file looks like

Row 1 is the stamp, row 2 the column names, and the report's rows follow.

```csv
Society,Green Acres CHS,Report,General ledger,As of,2026-12-26T10:15:04Z,Requested by,Meera Rao,Parameters,accountCode=1000; from=2026-04-01; to=2027-03-31
Account code,Account name,Date,Transaction,Description,Memo,Debit (paise),Credit (paise),Running balance (paise)
1000,Bank - Operating,,,Opening balance,,,,10000000
1000,Bank - Operating,2026-04-10,…,Vendor payout,,0,150000,9850000
```

- **Amounts are whole paise**, as in the API. Divide by 100 for rupees.
- **Formula-safe.** A text cell that starts with `=`, `+`, `-`, `@`, a tab or a carriage return is
  prefixed with an apostrophe. Numbers the report produced, negative ones included, stay numbers.
- **CSV** is UTF-8 with a byte-order mark, comma-separated, with CRLF line ends.
- **XLSX** has one sheet, `Report`, with the same rows. Numbers are numeric cells; everything else
  is a text cell, never a formula. A number too large for a spreadsheet to keep exactly is written
  as text.
- **Totals** are rows in the file, labelled `Total` or by section.
- The general ledger file holds the whole range; it is not paged.

## Not built yet

- **A list of my runs.** A run is reached only by its status link.
- **Reports outside the ledger.** Member statements, ageing, registers and arrears arrive with
  their own tickets and add a `ReportDefinition` each.
- **Database read timeout.** Each report snapshot has a 60-second timeout by default
  (`SOCIETIX_REPORTS_SNAPSHOT_TIMEOUT_SECONDS`). Rendering and file storage happen after the snapshot.
- **PDF.**
- **Scheduled delivery** (RPT-04, parked).
