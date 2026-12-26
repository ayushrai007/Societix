# SOC-100 part 2 — Accounting periods

**Status:** in review, not merged. [Part 2A](SOC-100.md#part-2a--accounting-periods-built) (periods,
requests and the posting rule) is built in PR #43 (V17). [Part 2B](SOC-100.md#part-2b--closing-built)
(close, reject, reopen, the financial-year close and the adjustments endpoint) is built in PR #44 (V22).
**Owner:** Aditya (`Adityarajkishan`). **Reviewer for this plan:** Aditya (`Adityarajkishan`).
**Codegen prompt:** [`SOC-100-part-2-accounting-periods.md`](../../codegen/prompts/backend/SOC-100-part-2-accounting-periods.md).
**Part 1 record:** [`SOC-100.md`](SOC-100.md) (ledger tables, merged in PR #17).

## Why this exists

SOC-100 part 1 made `ledger_transaction.period_id` mandatory, but no production code creates an
`accounting_period` row, and nothing enforces the `OPEN`, `CLOSING`, and `CLOSED` statuses. So no
feature can post to the ledger in a real society:

- SOC-106 payout execution returns `409 "No open accounting period contains the payout date"`
  (PR #25, recorded there as a known follow-up).
- SOC-101 invoices, SOC-103 settlements, and SOC-104 late fees will hit the same wall.

This describes the state before part 2A. Part 2 makes periods exist automatically, adds the close and reopen workflow, and enforces the
posting rule in the database. It stays under SOC-100 because it completes the ledger foundation that
SOC-100 owns and that the dd-01 deep-dive specifies. A new SOC id would split one table's rules
across two tickets.

## Where each decision came from

- **[Captain]** marks a choice the captain made directly: the three modes, `MONTHLY` as the default,
  and building periods now.
- **[Repo]** marks a rule that follows from existing repository rules or code (AGENTS.md
  non-negotiables, V11, SOC-106's `409`).
- **[Rec]** marks a Firstmate recommendation. The captain asked Firstmate to recommend how periods
  should work, so these are proposals for the team to confirm or change in review. They cover the
  lifecycle, the financial year, automatic creation, switching, reopening, and manual approval.

## Requirements

### R1. Period modes

1. **[Captain]** Every society has a period mode. The default is `MONTHLY`.
2. **[Captain]** A society may instead choose `ANNUAL`: one period per Indian financial year, which
   runs from 1 April to 31 March.
3. **[Captain]** A society may instead choose `MANUAL`: the society defines its own date ranges.
4. **[Rec]** The onboarding request (`POST /api/v1/societies`) accepts an optional
   `accountingPeriodMode`, default `MONTHLY`. Without it, a society that wants `ANNUAL` would be stuck
   with monthly periods until the next financial year, because switching never rewrites periods (R4).
5. **[Rec]** Every period, manual ones included, lies inside a single financial year. This keeps
   financial-year close (R6) well defined.

### R2. Invariants

1. **[Rec]** Periods of one society never overlap. The database enforces this with an exclusion
   constraint, not only application checks.
2. **[Rec]** `MONTHLY` and `ANNUAL` periods are contiguous: each starts the day after the previous
   one ends.
3. **[Rec]** `MANUAL` periods are contiguous too. A gap would leave dates on which nothing can post.
4. **[Repo]** A posting date must fall inside a period that accepts the posting (R7). Otherwise the
   posting fails with an explicit `409`, matching SOC-106's existing behaviour.
5. **[Repo]** Every period is tenant-owned: `tenant_id`, forced RLS, and the fail-closed UUID policy
   from V11.

### R3. Creating periods

1. **[Rec]** At onboarding, create the current financial year's periods: 12 monthly periods
   (April to March) or one annual period. A `MANUAL` society gets no generated periods; its
   Treasurer must create the first one before anything can post.
2. **[Rec]** All 12 months are created `OPEN`, including months before the onboarding date. Past
   months can then take imported history (SOC-200). The Treasurer closes them when done.
3. **[Rec]** A scheduled job keeps at least the next period created ahead of time. It runs
   daily through SOC-22's `DueWorkJob` and generates one whole financial year at a time. From 1 March
   (31 days before year end) it creates the next financial year's periods, using the mode in force
   for that year. A missed run catches up on its next run.
4. **[Rec]** The job computes "today" in `Asia/Kolkata`, whatever `SOCIETIX_JOBS_ZONE` is set to.
5. **[Rec]** For `MANUAL` societies the job creates nothing. It emits
   `treasury.period.coverage-low` once the last period ends within 15 days, so SOC-30 can later warn
   the Treasurer and Secretary.
6. **[Rec]** Existing societies are backfilled idempotently. Use both a migration and the
   job, sharing one SQL function, so deploys get immediate coverage and repeats are harmless:
   - V17 creates the `MONTHLY` policy and the current financial year's periods for every society
     that has no periods yet.
   - A society that already has period rows (only test fixtures today) is set to `MANUAL`, and its
     rows are left untouched.
   - If existing rows overlap or cross a financial-year boundary, V17 fails with a clear message
     instead of rewriting data.

### R4. Switching mode

1. **[Rec]** Switching between `MONTHLY` and `ANNUAL` affects future financial years only and never
   rewrites, splits, or merges existing periods.
2. **[Rec]** A switch takes effect from the first financial year that has no periods yet. Once the
   job has created next year's periods (from 1 March), a switch applies to the year after. The API
   response states the effective year.
3. **[Rec]** Switching to `MANUAL` takes effect after the last existing period. Switching from
   `MANUAL` back to a generated mode requires the last manual period to end on 31 March. Otherwise the
   switch returns `409`.
4. **[Rec]** A Treasurer requests a mode change and a different user with `SECRETARY` approves it,
   matching the manual-period rule (R8).

### R5. Lifecycle: `OPEN` → `CLOSING` → `CLOSED`

**[Repo]** V11 and dd-01 already define these three statuses. Who moves a period between them is a
**[Rec]**:

| Step | Who | Rule |
|---|---|---|
| Start close (`OPEN` → `CLOSING`) | `TREASURER` | **[Rec]** The period has ended, and every earlier period is `CLOSED` (periods close in date order). |
| Confirm close (`CLOSING` → `CLOSED`) | `SECRETARY` or `AUDITOR` | **[Rec]** A different user from the one who started the close. Re-checks that the period's debits equal its credits. |
| Reject close (`CLOSING` → `OPEN`) | Starter or confirmer | **[Rec]** A reason is required. |

1. **[Rec]** `CLOSING` blocks ordinary postings and accepts only adjustment entries.
2. **[Rec]** A `CLOSED` period is immutable. Nothing posts into it, and its dates and status
   cannot change, except through a reopen (R6).
3. **[Rec]** The roles come from SOC-12's `Role` enum; the maker-checker check compares user IDs, so
   one person holding both `TREASURER` and `SECRETARY` still cannot approve their own action.
4. **[Rec]** No closing journal is posted at month or year end in this increment. SOC-105 already
   derives retained surplus from the ledger, and a closing journal would zero the P&L for any date
   range that contains it. A year-end surplus transfer is a later follow-up (see the impact matrix).

### R6. Reopening and financial-year close

1. **[Rec]** Only the most recent `CLOSED` period can be reopened, and only while its financial
   year is still open. A reason is required, two people approve it, and an audit record is written.
2. **[Rec]** A `TREASURER` requests the reopen and a different `SECRETARY` or `AUDITOR` approves it.
   The reopen is refused while a later period is `CLOSING`.
3. **[Rec]** A reopened period goes back to `CLOSING`, not `OPEN`, so only adjustment entries can be
   posted. It is then closed again through the normal confirm step.
4. **[Rec]** Financial-year close permanently locks every period of that year. It is
   allowed only when all of the year's periods are `CLOSED` and no request is pending. A `TREASURER`
   requests it and a different `SECRETARY` or `AUDITOR` confirms it, typically after the statutory
   audit. In `ANNUAL` mode this is still a separate step from closing the single period.
5. **[Rec]** After financial-year close, corrections are adjusting entries in the current `OPEN`
   period. Reversals already follow this rule (dd-01 §8: post into the current open period).

### R7. Posting rule

| Period status | Ordinary entry | Adjustment entry |
|---|---|---|
| `OPEN` | Accepted | Accepted |
| `CLOSING` | `409` | Accepted |
| `CLOSED` | `409` | `409` |
| No period covers the date | `409` | `409` |

1. **[Rec]** `ledger_transaction` gains `entry_kind` (`ORDINARY` by default, or `ADJUSTMENT`) and
   `adjustment_reason`, which is required for adjustments.
2. **[Rec]** One shared service method resolves the period for a date and entry kind, locking the
   period row `FOR SHARE`. Every posting path uses it.
3. **[Rec]** A database trigger re-checks the same rule on every `ledger_transaction` insert. Status
   changes lock the period row `FOR UPDATE`, so no posting can slip into a period while it is being
   closed.
4. **[Rec]** A minimal `POST /api/v1/ledger/adjustments` (`TREASURER`, reason and balanced lines,
   `Idempotency-Key`) lets adjustments be posted in this increment. Without it, `CLOSING` cannot be
   used.
5. **[Rec]** Automated consumers (SOC-101 invoices, SOC-103 settlements, SOC-104 late fees) must not
   fail permanently on `409`. If the event's own date falls in a period that does not accept the
   posting, they post on the processing date in the current `OPEN` period. The original value date
   goes into the description or source reference. User-initiated postings (SOC-106 execute, manual
   adjustments) return `409` instead.

### R8. Manual periods

1. **[Rec]** A `TREASURER` creates or edits manual periods, and a `SECRETARY` approves before the
   change applies. The approver must be a different user.
2. **[Rec]** A new manual period starts the day after the latest period ends. An overlap or a gap is
   rejected with `409`. **Decided during review of part 2A:** a society's first manual period starts on
   1 April of its financial year, or the request returns `409`. The API only appends, so the earlier
   dates of that year could otherwise never be covered.
3. **[Rec]** Only `OPEN` manual periods can be edited. An edit may move the end of the latest period,
   or the boundary between two adjacent `OPEN` manual periods. An edit is rejected if it would leave an
   existing posting outside its period.

### R9. Isolation and audit

1. **[Repo]** All period data is tenant-isolated under forced RLS. Another society's periods and
   requests return `404` through the API and zero rows in SQL. A missing tenant context fails closed.
2. **[Rec]** Every state transition is audited. It writes an append-only
   `accounting_period_event` row (actor, action, from and to status, reason, request ID, time) and an
   outbox event in the same transaction. SOC-40's hash-chained audit log can consume these events
   once it lands.

## Planned design

This was written before the build. Part 2A differs from it in these points:

- There is no `label` column. The label is derived from the dates, so it cannot go stale.
- The mode chosen at onboarding is stored in `society.onboarding_period_mode`, because the
  `AFTER INSERT ON society` trigger needs it. `accounting_period_policy` decides from then on.
- A committed journal is sealed through `ledger_transaction.created_in_xact`, added in plan review.
- Reads also include one period by ID, and filters by status and date with keyset paging, added in plan
  review.

Part 2B differs from it in these points:

- It needed its own migration, V22. The close steps need somewhere to keep their `Idempotency-Key`, and the
  rules that depend on other rows (date order, the second person, the approved request) are now enforced by
  the database as well as the service.
- A reopened period cannot be returned to `OPEN` by rejecting its close. Otherwise one person could turn an
  approved reopen into an `OPEN` period, against R6.3.
- A financial year can close only if its periods cover every day from 1 April to 31 March. Reaching
  31 March is not enough: a society's first period may have started later, or a gap may predate V17. A
  closed year accepts no new period, so closing a partly covered year would leave dates that can never be
  covered.

**Migration `V17__create_accounting_period_lifecycle.sql` (reserved).** It follows SOC-31's applied
V14, SOC-40's V15, and SOC-14's V16. If V17 is taken when the implementation is ready, use the next free version.
It contains:

- `accounting_period`: add `financial_year_start`, `origin` (`GENERATED` or `MANUAL`), `label`, and
  close-actor columns. Add an exclusion constraint on
  `(tenant_id WITH =, daterange(starts_on, ends_on, '[]') WITH &&)`, which needs the trusted
  `btree_gist` extension. Add `UNIQUE (tenant_id, starts_on)` and a check that the period lies inside
  its financial year.
- `accounting_period_policy (tenant_id, effective_from, mode)`: the mode for each financial year.
- `accounting_financial_year (tenant_id, starts_on, status, closed_by, closed_at)`.
- `accounting_period_request`: maker-checker requests for `MODE_CHANGE`, `MANUAL_CREATE`,
  `MANUAL_EDIT`, `REOPEN`, and `FINANCIAL_YEAR_CLOSE`, with a `maker_id <> checker_id` check.
- `accounting_period_event`: append-only, with update and delete rejected by trigger.
- `ledger_transaction`: add `entry_kind` and `adjustment_reason`, plus a `BEFORE INSERT` trigger for
  the posting rule.
- Forced RLS and the V11 UUID policy on every new table. The runtime role gets column-level `UPDATE`
  only on lifecycle columns, guarded by a transition trigger, and never `DELETE`.
- `ensure_accounting_periods(tenant_id, as_of)`: an invoker-rights function used by an
  `AFTER INSERT ON society` trigger (as V11 does for fund seeding) and by the daily job. The backfill
  uses V11's temporary security-definer helper pattern.

**Job.** `AccountingPeriodJob implements DueWorkJob`. It finds the societies that need periods through
a narrow security-definer function, in the style of `outbox_pending_tenants`, then processes each
society in its own transaction with `app.tenant_id` set. That function needs a permanent `SELECT (id)`
on `society` for `societix_outbox_queue_reader`. Reviewers should accept that grant explicitly, and
`docs/database-migrations.md` must record it.

**API.** Under `/api/v1`. The tenant always comes from the JWT. Every mutating call takes an
`Idempotency-Key`. Errors use problem+json with code `SOC-409-CONFLICT-ACCOUNTING-PERIOD`. SOC-106 keeps its
own `SOC-409-PAYOUT`.

| Method and path | Role |
|---|---|
| `GET /accounting-periods?financialYear=2026&status=OPEN&from=...&to=...&cursor=...&limit=50` | `TREASURER`, `SECRETARY`, `AUDITOR` |
| `GET /accounting-periods/{id}` | same |
| `GET /accounting-periods/policy` | same |
| `POST /accounting-periods/{id}/start-close` | `TREASURER` |
| `POST /accounting-periods/{id}/confirm-close` | `SECRETARY`, `AUDITOR` (not the starter) |
| `POST /accounting-periods/{id}/reject-close` | starter or confirmer |
| `POST /accounting-period-requests` (`kind` + payload) | `TREASURER` |
| `POST /accounting-period-requests/{id}/approve` and `/reject` | `SECRETARY`, or `SECRETARY`/`AUDITOR` for `REOPEN` and `FINANCIAL_YEAR_CLOSE` (not the maker) |
| `POST /ledger/adjustments` | `TREASURER` |

**Events.** `treasury.period.created`, `treasury.period.closing-started`, `treasury.period.closed`,
`treasury.period.close-rejected`, `treasury.period.reopened`, `treasury.period.request-raised`,
`treasury.period.request-decided`, `treasury.period.coverage-low`, `treasury.period.mode-changed`,
and `treasury.financial-year.closed`. Document them in `docs/api/events.md`.

## Acceptance criteria

1. **AC-1** A new society gets 12 contiguous `OPEN` monthly periods covering the current financial
   year (1 April to 31 March), in the same transaction as onboarding.
2. **AC-2** A society onboarded with `ANNUAL` gets one `OPEN` period for the current financial year.
   A `MANUAL` society gets none.
3. **AC-3** The daily job creates the next financial year's periods from 1 March, using the mode in
   force for that year. Running it again creates nothing new.
4. **AC-4** V17 backfills every existing society idempotently, under the non-superuser,
   non-`BYPASSRLS` migration role.
5. **AC-5** Overlapping periods are rejected by the database. Generated and manual periods leave no
   gaps.
6. **AC-6** A mode change needs approval from a different `SECRETARY`. Switching between `MONTHLY`
   and `ANNUAL` changes only financial years that have no periods yet, and never alters an existing
   period.
7. **AC-7** A posting dated in an `OPEN` period succeeds. In a `CLOSING` period only adjustments
   succeed. In a `CLOSED` or missing period every posting fails with `409`. The database trigger
   enforces the same rule for direct SQL inserts.
8. **AC-8** Only a `TREASURER` can start a close, and only a different `SECRETARY` or `AUDITOR` can
   confirm it.
9. **AC-9** Reopening works only for the most recent `CLOSED` period of an open financial year, with
   a reason and a different approver. It returns the period to `CLOSING`.
10. **AC-10** Financial-year close needs all of the year's periods `CLOSED` and a different approver.
    Afterwards no period of that year can be reopened.
11. **AC-11** Manual periods are created or edited only after a different `SECRETARY` approves.
    Overlaps, gaps, and edits that would orphan a posting are rejected.
12. **AC-12** Every transition and request decision writes an audit row and an outbox event in the
    same transaction.
13. **AC-13** Society A cannot read or change society B's periods, policies, requests, or events, and
    a missing tenant context exposes nothing.
14. **AC-14** With periods in place, an approved SOC-106 payout executes, with no manual period
    insert.

## Acceptance-test plan

`AccountingPeriodIT` runs against PostgreSQL with Testcontainers, the runtime role, and
`set_config('app.tenant_id', ?, true)`, unless noted otherwise.

| # | Test | Proves |
|---|---|---|
| 1 | `onboardingCreatesTwelveContiguousMonthlyPeriodsForCurrentFinancialYear`: onboard on 2 Dec 2026 and expect 1 Apr 2026 to 31 Mar 2027, all `OPEN`, with no gaps. | AC-1 |
| 2 | `onboardingWithAnnualModeCreatesOneFinancialYearPeriod` and `manualModeCreatesNoPeriods` | AC-2 |
| 3 | `manualCreateAndEditRequireDifferentSecretaryApproval`: the maker's own approval is `409`, a different `SECRETARY` applies the change, and `TREASURER`-only approval is `403`. | AC-11 |
| 4 | `manualPeriodOverlapAndGapAreRejected`: the API returns `409`, and a direct SQL overlap insert hits the exclusion constraint. | AC-5, AC-11 |
| 5 | `manualEditThatOrphansAPostingIsRejected` | AC-11 |
| 6 | `rollingJobCreatesNextFinancialYearFromFirstMarchIdempotently`: runs on 28 Feb (nothing), on 1 Mar (next year), and twice more (no change), including the `Asia/Kolkata` date at 23:30 UTC. | AC-3 |
| 7 | `modeSwitchAffectsOnlyFutureFinancialYears`: the switch needs a different `SECRETARY` approval, existing rows are byte-identical afterwards, and a switch after 1 March lands one year later. | AC-6 |
| 8 | `postingIntoOpenPeriodSucceeds` | AC-7 |
| 9 | `closingPeriodAcceptsOnlyAdjustments`: an ordinary posting is `409`, and an adjustment with a reason succeeds. | AC-7 |
| 10 | `closedPeriodAndUncoveredDateRejectAllPostings`, through the API and direct SQL | AC-7 |
| 11 | `closeRequiresTreasurerStartAndDifferentSecretaryOrAuditorConfirm`: self-confirm is `409`, wrong roles are `403`, an out-of-order close is `409`, and the trial balance is re-checked. | AC-8 |
| 12 | `concurrentPostingCannotSlipIntoPeriodBeingClosed`: two connections, `FOR UPDATE` against `FOR SHARE`. | AC-7, AC-8 |
| 13 | `reopenOnlyMostRecentClosedPeriodBeforeFinancialYearClose`: covers an older period, a missing reason, self-approval, a later `CLOSING` period, and a closed year. Each is rejected, and a valid reopen returns `CLOSING`. | AC-9 |
| 14 | `financialYearCloseLocksAllMonthsPermanently` | AC-10 |
| 15 | `everyTransitionWritesAuditRowAndOutboxEventAtomically`, plus `periodEventsAreAppendOnly` | AC-12 |
| 16 | `societiesCannotReadOrChangeEachOthersPeriodsAndMissingContextFailsClosed`: every new table, plus API `404`s | AC-13 |
| 17 | `AccountingPeriodMigrationRoleIT`: upgrades from V12 to latest under the deploy role, backfills, sets pre-existing rows to `MANUAL`, and is safe to run again. | AC-4 |
| 18 | `approvedPayoutExecutesOnceOnboardingPeriodsExist`: SOC-106 end to end with no fixture period. It lives in part 2A, which merges after SOC-14 (V16 before V17). | AC-14 |
| 19 | `AccountingPeriodCalendarTest` (unit): financial-year boundaries, February in 2027 and 2028, onboarding on 31 March and 1 April, and labels. | AC-1, AC-3 |

## Cross-SOC impact

**Captain-owned** means Aditya owns or co-owns the SOC (see [`05-building-it.md`](../../05-building-it.md)).

| SOC | Owner | Impact | Required now | Later follow-up |
|---|---|---|---|---|
| **SOC-105** statements (PR #24) | Aditya (captain) | Date-range reports keep working unchanged. Statements by period are a convenience on top. | None. PR #24 can merge as is. | Accept `periodId` or `financialYear` as an alternative to `from`/`to`, and label figures provisional unless every covered period is `CLOSED`. |
| **SOC-106** payout execution (PR #25) | Aditya (captain) | Submission and confirmation now resolve ordinary user postings through the shared method. Execution starts working once onboarding creates periods. | The switch is completed in part 2A; trigger period rejections retain SOC-106's `409`. Test 18 proves the payout flow. | None. |
| **SOC-101** invoice posting | Shree | Invoices post as `ORDINARY` entries and need an `OPEN` period. | Use the shared period method and the automated-consumer rule (R7.5) when it is built. | None |
| **SOC-102** VAN / UPI VPA | Shree | Posts nothing to the ledger. | None | None |
| **SOC-103** settlement posting (pair, in progress) | Aditya + Shree (captain co-owns) | Settlements must never be lost on `409`. | Keep settlements retryable on `409` (R7.5) and resolve the period in one helper. Until part 2A merges (Mon 7 Dec), test fixtures insert periods, as SOC-106 does. Switch the helper to the shared method during SOC-103's buffer days. | Block period close while unmatched payments exist (dd-01 §7). |
| **SOC-104** late-fee posting | Shree | Late fees post as `ORDINARY` entries. | Use the shared period method and R7.5. | None |
| **SOC-200** full-history import | Aditya | Onboarding creates only the current financial year, so dates in earlier years have no period. Decided 2026-12-15: import the full transaction history. | Keep the schema open for periods before a society's first one. | SOC-200 creates the earlier years' periods through its import path, posts the history tagged with the import source, then closes those periods with maker-checker. See Delta 3 and the [import plan](SOC-200-history-import.md). V17 already allows this; see [earlier financial years](SOC-100.md#earlier-financial-years-soc-200). |
| SOC-202 / SOC-203 | Aditya | Verification and parallel run can compare figures per period. | None | SOC-202 checks the imported history at each period end. SOC-203 compares entries after the cut-over date. |
| SOC-10 onboarding API | Ayush | Optional `accountingPeriodMode` field (R1.4). | Part 2A updates `docs/api/societies.md`. | None |
| SOC-40 audit log | Ayush | Part 2 keeps its own append-only events. | None | Feed period events into the hash chain. |
| SOC-30 notifications | Ayush | `coverage-low` and pending-approval events. | None | Deliver them to the Treasurer and Secretary. |

## Delivery plan

**[Rec]** Ship two implementation PRs under SOC-100, each kept near the repository's 400-line guide:

- **Part 2A (3 points):** V17, policy and generation, onboarding and backfill, the daily job,
  manual-period and mode-change requests, the posting rule with entry kinds, and the trigger. Tests
  1–8, 10, 16–19. Scheduled for Sat 5 to Mon 7 Dec, before Milestone 3, because SOC-103's posting
  needs it.
- **Part 2B (2 points):** close, reject, reopen, financial-year close, and the adjustments endpoint.
  Tests 9, 11–15. Scheduled for Wed 16 and Thu 17 Dec, using Aditya's SOC-162 prep days.

If the team prefers one PR, schedule Sat 5 to Wed 9 Dec instead. That uses all of Aditya's remaining
SOC-103 buffer.

**Out of scope:** closing journals and the year-end surplus transfer, period selectors in reports,
web or mobile screens, notification delivery, SOC-200 import, and changes to SOC-101 through SOC-106
code.

## Open questions for review

Answers used: (1) yes, onboarding takes an optional `accountingPeriodMode`; (2) `CLOSING`, built in
part 2B and still open to objection in its review; (3) past months start `OPEN`; (4) yes, recorded in
[`database-migrations.md`](../../database-migrations.md); (5) the redirect rule applies.

1. Should the onboarding API take `accountingPeriodMode` (R1.4), or should onboarding stay
   `MONTHLY`-only with a one-time exception for the first year?
2. Should a reopened period go back to `CLOSING` (recommended) or `OPEN`?
3. Should past months of the onboarding year start `OPEN` (recommended) or `CLOSED`?
4. Is a permanent `SELECT (id) ON society` grant for the queue-reader role acceptable for the job's
   tenant enumeration?
5. Should the automated-consumer redirect rule (R7.5) apply, or should those consumers retry and park
   on `409`?

## Review deltas (NoBrokerHood comparison, 2026-12)

The NoBrokerHood comparison (item **FIN-01**) keeps this plan as written and adds three deltas. The
reasons are in the change register, `docs/reviews/nobrokerhood-comparison-changes.md`. The sections
above are unchanged, except the status line and the SOC-200 and SOC-202/203 rows of the impact table.
Deltas 1 and 2 are in PR #43 (V17), which is not merged, so they may still change in review. Delta 3 is
**Planned** and built by SOC-200.

### Delta 1. Seal journals once committed

**Risk.** V11 blocks `UPDATE` and `DELETE` on journals and checks at commit that each transaction
balances. It does not stop a later database transaction from inserting **new** `ledger_entry` rows
with an old `txn_id`. Two extra lines of equal size (for example Dr expense 500, Cr bank 500) keep the
old journal balanced, so the deferred check passes. The R7 posting rule fires on
`ledger_transaction` insert only, so the extra lines would also skip the period check. A posted
journal, even one in a `CLOSED` period, could then change silently.

**Change.** Add a `BEFORE INSERT ON ledger_entry` trigger. It rejects a line whose `txn_id` belongs to
a `ledger_transaction` committed in an earlier database transaction. PR #43 does this: V17 adds
`ledger_transaction.created_in_xact XID8`, filled from `pg_current_xact_id()`, and the trigger compares it
with the current transaction. Journals older than V17 have no value there and count as committed.

**Tests to add to `AccountingPeriodIT`:** appending a balanced pair of lines to a committed journal
fails, through direct SQL and under the runtime role; adding lines to a journal inside the same
database transaction that created it still works.

### Delta 2. Read API for periods

- `GET /api/v1/accounting-periods?status&from&to`: a keyset-paged list. Roles: `TREASURER`, `SECRETARY`,
  `AUDITOR`.
- `GET /api/v1/accounting-periods/{id}`: one period with its status, dates, financial year and close
  actors. Another society's id returns `404`.

The treasurer screens need these, and so does SOC-202 import verification. The path is
`/api/v1/accounting-periods` (PR #43).

### Delta 3. Society history: decided 2026-12-15

**Decided:** SOC-200 imports a society's **full transaction history**, and keeps every other piece of
source data for later features. The alternative, loading only the balances on one date, was not chosen,
so part 2 has no endpoint for that.

In short:
- SOC-200 creates the earlier financial years' periods through a dedicated import path, in the
  society's mode.
- The export's own starting balances are posted as one balanced journal on its first date. The history
  would not tie out without it.
- The history is posted as ordinary entries, tagged with the import source and a stable source key, so
  a second run does not duplicate anything.
- Those periods are then closed with maker-checker.

The full design, the rules for retained source data and the open questions are in
[`SOC-200-history-import.md`](SOC-200-history-import.md).

**What part 2 must do:** allow periods earlier than a society's first one. R8.2 (a new period follows
the latest) applies to the manual-period request, not to the import path. SOC-200 builds everything
else, and still waits for part 2.

**Built by SOC-200 part 3 (rules decided 2026-12-26):** the import's commit adds the earlier years'
periods in the society's own mode, the one exception to R8.2, with the usual `PERIOD_CREATED` events. It
is refused once any period is `CLOSED`, and adds no earlier period while one is `CLOSING`. See
[earlier financial years](../../api/imports.md#earlier-financial-years-soc-200-part-3).

### First manual period and financial-year close: decided 2026-12-16

- A society's first manual period must start on 1 April of its financial year.
- A financial year closes only when its periods cover it without a break from 1 April to 31 March.

This applies to PRs #43 and #44. #43 enforces the 1 April start from head `672ed94` (checked
2026-12-17): a first manual period that starts on any other date is refused with `409`, and V17
already refuses gaps between neighbouring periods. #44 (head `1302de4`) is stacked on an older #43
head and still needs to rebase onto it. Its year-close check only requires the periods to reach
31 March, so it must still check continuous cover from 1 April.

### Related, but not part 2

- **Manual vouchers (FIN-08)** are **SOC-109**, not part 2. Part 2 keeps only the minimal
  `POST /api/v1/ledger/adjustments` it already plans. SOC-109 later adds voucher types, series
  numbers and maker-checker, and reuses the same period rules.
- **Never delete posted entries (DNC-03).** No setting, role or job may delete a posted journal or
  line. Corrections are reversals or adjustments in an open period, and closed periods stay sealed.
