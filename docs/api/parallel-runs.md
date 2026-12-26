# Parallel run API (SOC-203)

Before a society stops using its old accounting system, it keeps both systems running for a while and
compares them. The full history is imported up to the **cut-over date**, the last imported date of the
committed imports ([imports.md](imports.md)). From the next day the society keeps its books in both systems,
and the treasurer uploads the old system's figures. They are **compared, never posted**: nothing from an
upload reaches the ledger, and an import commit with a new journal dated after the cut-over date is refused,
so no entry is counted twice. Once the latest comparison is clean for the whole run, the treasurer switches
over, which records the date and nothing else.

Task notes and decisions: [SOC-203.md](../tasks/SOC-203.md). Migration `V60__create_parallel_runs.sql`.

## Roles

| Endpoint | Roles |
|---|---|
| Start, change the end date, upload a comparison, switch over | `TREASURER` |
| Read runs, comparisons and lines | `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT` (the readers of the ledger reports and of SOC-202's verification) |

Every command takes an `Idempotency-Key`; a replay with the same key and request answers the first response
with `Idempotent-Replayed: true`, and the same key with another request is `409 SOC-409-IDEMPOTENCY-CONFLICT`.
Another society's run is `404 SOC-404-NOT-FOUND-PARALLEL-RUN`. Lists are `{items, nextCursor}`.

## Start: `POST /api/v1/parallel-runs`

Body `{"endsOn": "2027-01-30"}`, or `{}`.

- The cut-over date is the latest last imported date of the society's `COMMITTED` imports (the last voucher
  date, else the date of the opening journal). The run's import (`importId`) is that import; its ledger
  mapping maps the old system's ledgers to accounts.
- `startsOn` is the day after the cut-over date, so every later day is compared and none falls between the
  import and the comparison.
- `endsOn` defaults to **30 days counting the first day** (`startsOn` + 29) [Decided 2026-12-26]. It must not
  be before `startsOn` (`400 SOC-400-VALIDATION-PARALLEL-RUN`).

`201` with the run and a `Location`. Refused with `409 SOC-409-CONFLICT-PARALLEL-RUN` when no import is
committed or a run is already `RUNNING`, and `409 SOC-409-INVALID-TRANSITION-PARALLEL-RUN` once the society
has switched over.

```json
{
  "id": "…", "status": "RUNNING", "version": 0, "importId": "…",
  "cutoverDate": "2026-12-22", "startsOn": "2026-12-23", "endsOn": "2027-01-21",
  "startedBy": "…", "startedAt": "…",
  "latestComparison": {"id": "…", "comparisonNumber": 2, "status": "CLEAN", "throughDate": "2027-01-21"},
  "readyToSwitchOver": true,
  "switchOver": null
}
```

`readyToSwitchOver` is true when the run is `RUNNING` and its latest comparison is `CLEAN` and its
`throughDate` equals `endsOn`. It covers the comparison only: the switch-over also checks that the imports are
verified and that the ledger has not changed since that comparison. `switchOver` is `{switchedOverOn, switchedOverBy, switchedOverAt}` once the society switched over.

## Change the end date: `PUT /api/v1/parallel-runs/{id}/end-date`

Body `{"expectedVersion": 0, "endsOn": "2027-01-10"}`. Only while `RUNNING`; a stale version is
`409 SOC-409-STALE-VERSION`, an end before `startsOn` is a `400`. An earlier end date lets a society switch
over sooner; a later one extends the run.

## Compare: `POST /api/v1/parallel-runs/{id}/comparisons`

`multipart/form-data`: `kind` (`TALLY_XML`, `LEDGER_SHEET` or `TRIAL_BALANCE`), `file`, and an optional
`through` date. The file is read, compared and dropped; only its SHA-256 and size are kept with the lines.

- **The compared range** runs from the run's `startsOn` through `through`, which defaults to `endsOn`, or
  today when that is earlier. `through` must lie between `startsOn` and that default (`400`); before the run's
  first day has come there is nothing to compare (`409 SOC-409-CONFLICT-PARALLEL-RUN`).
- **An export** (`TALLY_XML`, `LEDGER_SHEET`) is read with the import readers and mapped with the run's
  import mapping. Its opening balances plus its entries dated before `startsOn` give the opening; its entries
  inside the range give the debits and credits; entries after `through` are counted in `entries.afterRange`
  and not compared. So the export must hold every entry since the date of its opening balances (for Tally,
  the books' opening), as for the import: otherwise the opening and closing differ by the missing entries.
  Cancelled vouchers are left out, as in the import. Tally's stated closing balances are not compared here:
  the export does not say on which date they stand, and the range's own entries are compared instead.
- **A trial balance** (`TRIAL_BALANCE`, CSV or `.xlsx`) is the old system's trial balance for exactly the
  compared range: columns `Ledger` (or `Particulars`), `Opening Balance`, `Debit`, `Credit`,
  `Closing Balance`; balances as `1,500.00 Dr` / `1,500.00 Cr` or signed (negative is a credit). Every row must
  add up, a ledger appears once, the trial balance must balance, and a `Total` / `Grand Total` row, if any,
  must equal the sum. Ledger names are mapped with the run's import mapping, as for an export.
- **Societix's side** is the general ledger: every entry on the account up to `through`, whoever posted it,
  with everything before `startsOn` as the opening.
- A file that does not read cleanly is refused whole (`400 SOC-400-VALIDATION-PARALLEL-RUN`, naming the first
  error's location, never a field's value). Only a `RUNNING` run takes comparisons
  (`409 SOC-409-INVALID-TRANSITION-PARALLEL-RUN`).

`201` with the comparison:

```json
{
  "id": "…", "runId": "…", "comparisonNumber": 1, "sourceKind": "TALLY_XML", "status": "CLEAN",
  "latest": true, "fileSha256": "…", "fileSizeBytes": 18234,
  "fromDate": "2026-12-23", "throughDate": "2026-12-24",
  "entries": {"inRange": 1, "afterRange": 1},
  "comparedOn": "2026-12-26",
  "counts": {"lines": 4, "matched": 4, "mismatched": 0, "unverifiable": 0},
  "createdBy": "…", "createdAt": "…"
}
```

`status` is `CLEAN` only when every line is `MATCHED`; any `MISMATCHED` or `UNVERIFIABLE` line makes it
`DIFFERENCES`. `entries` is null for a trial balance. `GET /api/v1/parallel-runs/{id}/comparisons` lists
them newest first; `GET …/comparisons/{comparisonId}` reads one.

### Lines: `GET /api/v1/parallel-runs/{id}/comparisons/{comparisonId}/lines`

Optional `status` filter, `cursor`, `limit`. One line per account, and one per old-system ledger with
amounts but no mapping. Nothing is dropped.

```json
{
  "position": 0, "scope": "ACCOUNT", "accountCode": "IMP-BANK", "sourceLedger": null,
  "source":     {"openingMinor": 150000, "debitMinor": 20000, "creditMinor": 0, "closingMinor": 170000},
  "societix":   {"openingMinor": 150000, "debitMinor": 25000, "creditMinor": 0, "closingMinor": 175000},
  "difference": {"openingMinor": 0, "debitMinor": 5000, "creditMinor": 0, "closingMinor": 5000},
  "status": "MISMATCHED", "reason": "AMOUNTS_DIFFER"
}
```

Amounts are paise, debit positive; `difference` is Societix less the old system. The opening is compared by
balance (a trial balance states a net opening); debits, credits and closing are compared as they are.

| Status | Reason | Meaning |
|---|---|---|
| `MATCHED` | — | Opening, debits, credits and closing are equal |
| `MISMATCHED` | `AMOUNTS_DIFFER` | Some of them differ |
| `MISMATCHED` | `NOT_IN_SOURCE` | Societix has amounts on an account that no mapped old-system ledger with amounts names |
| `UNVERIFIABLE` | `ACCOUNT_NOT_IN_LEDGER` | A mapped account code is not a ledger account of the society; `societix` and `difference` are null |
| `UNVERIFIABLE` | `UNMAPPED_SOURCE_LEDGER` | An old-system ledger with amounts has no mapping; `accountCode`, `societix` and `difference` are null |

`scope` is `ACCOUNT`, the per-account general ledger. Per-member statements of account wait for member
billing (SOC-101); they will be lines with their own scope.

## Switch over: `POST /api/v1/parallel-runs/{id}/switch-over`

Body `{"expectedVersion": 0}`. Allowed only while `RUNNING`, and only when:

1. the latest comparison is `CLEAN` [Decided 2026-12-26];
2. its `throughDate` equals `endsOn` exactly. After the end date is moved earlier, a clean comparison through
   a later date is not accepted: differences on two days can cancel out over the longer range, so the run is
   compared again through the new end date;
3. every committed import's latest verification run (SOC-202) is `VERIFIED` or `ACCEPTED`
   [Decided 2026-12-26];
4. the ledger's totals through `throughDate` are still the ones the comparison read. Each comparison stores a
   SHA-256 of the Societix side it compared; the switch-over reads the ledger again and compares. A posting
   dated on or before `throughDate` since the comparison (one dated after `endsOn` is not compared and does not
   count) means comparing again.

Otherwise `409 SOC-409-CONFLICT-PARALLEL-RUN` says which: no comparison yet, differences, not compared through
the end date, `Import {id} is not verified …`, or `The ledger has changed through {date} since comparison
{n} …`. An accepted difference does not count as clean. The database refuses a switch-over made around the
service unless checks 1 and 2 hold.

The switch-over holds the society's period lock and the rows of the unclosed periods through `endsOn` while it
reads the ledger, so a posting in progress there commits first (and is read), and a new one waits until the
switch-over has committed.

`200` with the run: `status` `SWITCHED_OVER` and `switchOver.switchedOverOn` (the society-local date).
Switching over records that date, who and when, and changes nothing else: every other part of the app works
as before. Afterwards the run takes no comparison or change, and no new run starts.

## Audit

`PARALLEL_RUN_STARTED`, `PARALLEL_RUN_END_DATE_CHANGED`, `PARALLEL_COMPARISON_RECORDED` and
`PARALLEL_RUN_SWITCHED_OVER` are written to the audit chain by database triggers.
