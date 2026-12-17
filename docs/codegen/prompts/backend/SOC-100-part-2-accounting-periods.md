# SOC-100 part 2 — Accounting periods (monthly, annual, or manual) and period close

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-100** (part 2) · component **Treasury** · sprint **W4–W6** ·
size **5 point(s)**, delivered as part 2A (3) and part 2B (2) · priority **Highest**.

Part 1 (ledger tables, V11) is merged. The full, reviewed requirements are in
[`docs/delivery/tasks/SOC-100-accounting-periods.md`](../../../delivery/tasks/SOC-100-accounting-periods.md).
Treat that document as the spec. Where it conflicts with dd-01 §7, the spec wins.

> **Hard internals:** read [`this deep-dive`](../../../archive/deep-dives/dd-01-double-entry-ledger.md) §5, §7 and §8 for locking and correction rules.

## Goal
Make accounting periods exist and behave correctly, so every feature can post to the ledger:
- Each society has a period mode: `MONTHLY` by default, `ANNUAL` (April to March), or `MANUAL`.
- Periods are generated at onboarding and kept ahead by a daily job. Existing societies are
  backfilled.
- Periods never overlap and leave no gaps.
- Periods move `OPEN` → `CLOSING` → `CLOSED` under maker-checker, with a restricted reopen and a
  financial-year close.
- Every posting is checked against the period's status.

## Preconditions (must already exist)
SOC-100 part 1, SOC-12, SOC-20, SOC-22. Part 2B also needs part 2A.
V17 is reserved for this task because SOC-31's V14 and SOC-40's V15 are already applied, SOC-14 uses V16, and Flyway
rejects an older version arriving after a newer one. Keep the V17 reservation or take the next free
version if the migration sequence changes again.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: FIN-01.

- Delta 1, sealing (FIN-01): add a BEFORE INSERT rule on ledger_entry that rejects a line for a transaction committed in an earlier database transaction. V11's triggers block UPDATE and DELETE only, so two balanced lines could otherwise be appended to an old journal.
- Delta 2, read API (FIN-01): GET /api/v1/accounting-periods and /{id} for the treasurer UI and SOC-202 import verification.
- Delta 3, society history (FIN-01): decided 2026-12-15. SOC-200 imports the full transaction history. Part 2 builds no separate endpoint for loading balances; it only keeps the schema open for SOC-200 to add earlier financial years' periods before the first existing one. See [the import plan](../../../delivery/tasks/SOC-200-history-import.md).
- Manual vouchers with types and series are SOC-109 (FIN-08), not part 2.

### Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review).
- **Part 2A:** migration V17, period policy, generation (onboarding trigger, V17 backfill, and the
  daily `DueWorkJob`), manual-period and mode-change requests with maker-checker, `entry_kind` on
  `ledger_transaction`, the shared period method, and the insert trigger.
- **Part 2B:** start, confirm, and reject close; reopen; financial-year close; and
  `POST /api/v1/ledger/adjustments`.

Update `docs/database-migrations.md`, `docs/api/events.md`, and `docs/api/societies.md`, and add an
API doc for the new endpoints.

## Acceptance criteria (all must be demonstrably met)
AC-1 to AC-14 in the spec. In short:
- onboarding creates the current financial year's periods (12 monthly or 1 annual; none for manual)
- the daily job creates the next year from 1 March, idempotently, and V17 backfills existing societies
- periods never overlap and leave no gaps, and manual changes need a different `SECRETARY`'s approval
- a mode switch affects future financial years only
- postings: `OPEN` accepts everything, `CLOSING` accepts adjustments only, and `CLOSED` or an
  uncovered date returns `409`, in the API and the DB trigger
- a close is started by a `TREASURER` and confirmed by a different `SECRETARY` or `AUDITOR`
- reopen applies only to the most recent `CLOSED` period of an open year, with a reason and a different
  approver, and financial-year close locks the year permanently
- every transition is audited and emits an outbox event in the same transaction
- an approved SOC-106 payout executes once onboarding periods exist
- (part 2) a ledger line cannot be appended to a transaction committed earlier (journal sealing)
- (part 2) GET /api/v1/accounting-periods?status&from&to and GET /api/v1/accounting-periods/{id} work for treasurer, secretary and auditor
- (part 2) the schema lets SOC-200's import path add earlier financial years' periods before a society's first period, without gaps or overlaps; part 2 builds no separate endpoint for loading balances
- (part 2) a society's first manual period must start on 1 April of its financial year, or it is refused with 409 (decided 2026-12-16; PR #43)
- (part 2) a financial year closes only when its periods cover it without a break from 1 April to 31 March (decided 2026-12-16; PR #44)

## Tests to write
- The 19 tests in the spec's acceptance-test plan, each named against its AC.
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: every new society-owned table must prove society A cannot read
  or write society B, and that a missing tenant context exposes nothing.

## Out of scope
Closing journals and the year-end surplus transfer, period selectors in SOC-105 reports, client
screens, notification delivery, SOC-200 historical import, and code changes in SOC-101 through
SOC-106. Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
