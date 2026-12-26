# SOC-202 — Balance verification after import

Merge state: **Open**, not merged. Owner: Aditya. Stacked on SOC-200 part 2 (#85, branch
`fm/soc-200-import-jobs`); the PR is retargeted to `master` once #85 merges. Migration `V58`, after
V57 (SOC-168). API: [imports.md](../../api/imports.md#verification-soc-202-post-apiv1importsidverifications).

## What was built

After a history import is committed, the treasurer uploads the same file again and Societix compares the
source with the ledger, **per mapped account**, at:

- the **opening date** (the source's opening balances against the ledger before that date plus the
  import's opening journal),
- **every accounting period end** inside the import (balance at the end, and debits and credits since the
  previous checkpoint),
- the **last imported date**, when no period ends on it,
- and, when the Tally file states `CLOSINGBALANCE` per ledger, Tally's own closing balance against the
  ledger on the last imported date. That is the one check that does not come from the same vouchers we
  posted: it catches an export that is missing vouchers.

Each run stores one line per account and checkpoint with source and ledger debits, credits and balance,
the balance of ledger entries the import did not post, the difference, a status (`MATCHED`,
`MISMATCHED`, `UNVERIFIABLE`) and a reason. Nothing is dropped: an account the import touched has a line
at every checkpoint, a source ledger with amounts but no mapping gets an `UNVERIFIABLE` line, and a
database check makes the run's counts equal its lines. A run is `VERIFIED` only when every line matched;
otherwise it stays `MISMATCHED` until a treasurer records an audited acceptance with a reason.

A period that overlaps a committed import cannot start closing, or be confirmed closed, until the
import's latest run is `VERIFIED` or `ACCEPTED` (`PeriodCloseGuard`, a treasury interface the migration
module implements, so treasury does not depend on migration). Publishing a run or an acceptance takes the
society's period lock that every close step takes first (`PeriodCloseLock` in treasury's `posting`
interface), after the import job's row lock, so a close reads the latest run consistently. Lock order:
import job → society period lock → period row or run row; the guard only reads. If the run is published
first, the close sees it and a `MISMATCHED` run refuses the close; if the close step holds the lock
first, the run waits, the period closes against the earlier run, and the new run is then the latest one
and holds any later close (see [imports.md](../../api/imports.md#closing-the-imported-periods)).

Code: `com.societix.migration.imports` (`ImportVerificationController`, `ImportVerificationService`,
`VerificationCalculator`, `ImportVerificationRepository`, `ImportVerificationCloseGuard`), and in
treasury's `posting` named interface `HistoryLedgerReads` (periods, accounts and daily ledger totals for
an import), `PeriodCloseGuard` and `PeriodCloseLock` (implemented by `PeriodCloseLockService`). `TallyXmlReader` now also reads a ledger's optional `CLOSINGBALANCE`
(a malformed one is a read error, like a malformed opening balance).

## Acceptance criteria

| Criterion | Test |
|---|---|
| Imported totals are compared to source totals | `ImportVerificationIT.aCleanImportIsVerifiedWithEveryLineMatchedAndAReplayRecordsNothingTwice`; `VerificationCalculatorTest` |
| Any variance is flagged line by line | `ImportVerificationIT.aStatedClosingBalanceThatDiffersIsFlaggedOnItsOwnLineAndAcceptedOnlyWithAnAuditedReason` (one `MISMATCHED` line with source, ledger and difference); `entriesTheImportDidNotPostOnAMappedAccountAreFlaggedAsOtherLedgerEntries` (pre-existing entries in the overlap); `anUnmappedSourceBalanceAndAStrayImportedAccountAreNeverDropped` (`UNVERIFIABLE` and `NOT_IN_SOURCE`); `VerificationCalculatorTest` (missing ledger account, incomplete stated closing, entries that cancel out) |
| A zero-variance import is marked verified | the first test: run `VERIFIED`, all lines `MATCHED` |
| Compared per mapped account at the starting date, every period end the source can report, and the last imported date | `aPeriodHoldingAnUnverifiedImportCannotStartClosingUntilTheImportIsVerified` (`OPENING`, `PERIOD_END`, `LAST_DATE` lines); `VerificationCalculatorTest.everyAccountMatchesAtTheOpeningThePeriodEndAndTheLastDate` |
| Imported periods cannot close until the import is verified, then close with maker-checker | the same IT: `start-close` is `409` before verification and `200` after; the normal close rules (second person confirms) are unchanged |
| A close and a newer verification run never disagree | `aMismatchedRunPublishedFirstMakesAConcurrentConfirmCloseWaitAndRefuse` (the confirm waits for the run, then is refused; the period stays `CLOSING`); `aConfirmCloseHoldingTheLockFirstMakesTheNewRunWaitAndBeRecordedAfterTheClose` (the run waits, the period is `CLOSED` against run 1, run 2 is then the latest `MISMATCHED` run); two real transactions with latches, no deadlock |
| Never silently drop a discrepancy | database: counts equal lines (deferred check), `VERIFIED` only with no other line, lines insert-only; acceptance keeps the lines (`runsAndLinesCannotBeChangedOrDeletedAndCountsMustEqualTheLines`) |
| Roles, tenancy, idempotency | `onlyTheTreasurerRunsAVerificationAndTheLedgerReportReadersMayReadIt`, `anotherSocietyCannotSeeOrRunTheVerification`, replays in the first two tests |

## Decisions for Kanha

Each one is built with the suggestion shown; changing it later is small.

1. **Who may accept a mismatch.** Built: one `TREASURER`, with a reason (1 to 1000 characters), audited.
   Alternative: a second person (`SECRETARY` or `AUDITOR`) countersigns, as the commit does. Suggestion:
   keep one treasurer for now; the ticket's goal is that the treasurer trusts the numbers, and the
   acceptance is in the audit chain.
2. **Entries the import did not post count as differences.** If a mapped account already has Societix
   entries in the imported dates, the line is `MISMATCHED` with reason `OTHER_LEDGER_ENTRIES` and their
   balance shown, rather than being left out of the comparison. Suggestion: keep (never hide), and accept
   with a reason when the overlap is expected.
3. **Tally's stated closing balance is a hard check.** A `STATED_CLOSING` difference blocks `VERIFIED`
   like any other. A ledger record without `CLOSINGBALANCE` states zero, as a missing
   `OPENINGBALANCE` does. Suggestion: keep.
4. **Which periods the close rule holds.** Built: every period that overlaps a committed import's dates,
   including current-year periods that part 2 imports into, not only the earlier years' periods (whose
   import path is not built yet). Suggestion: keep.
5. **Roles.** Run and accept: `TREASURER` only. Read: `TREASURER`, `SECRETARY`, `AUDITOR`, `ACCOUNTANT`,
   the readers of the ledger reports, because the lines are account totals, not source rows (the import
   job itself is read by `TREASURER`, `SECRETARY`, `AUDITOR`). Should a `SECRETARY` also run it?
6. **When "verified" starts the 1-year retention clock** (decided 2026-12-25). Suggestion: the first time
   the latest run is `VERIFIED` or `ACCEPTED`, not reset by a later run. Not built: there is no retention
   job until files are stored (SOC-52).
7. **Run automatically after the commit?** Built: the treasurer runs it. It could also run in the commit
   transaction. Suggestion: keep it a separate step; the commit's reviewer and the verifying treasurer are
   usually different people.

## Not built

- Storage of the file (SOC-52): a run takes the file again and checks its SHA-256, as the commit does.
  When verification reads a stored file or retained rows, that read must be written to the access log
  (SOC-144); today no retained data exists, so nothing is logged.
- A verification summary on `GET /api/v1/imports/{id}`; the list endpoint shows the latest run.
- Per-member (per-unit) checks: `UNIT` mappings still post to their account (SOC-101 follow-up).
- Checkpoints at period ends of earlier financial years exist only once SOC-200's earlier-years path
  creates those periods; the calculator already uses whatever periods the society has.
- Closing the imported periods automatically; they close with the normal maker-checker steps.
