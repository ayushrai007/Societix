# SOC-200 — Import engine for Tally / Excel exports

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-200** · component **Migration** · suggested sprint **W5** ·
size **3 point(s)** · priority **Medium**.

## Goal
Build the importer that reads a society's old accounting data (Tally XML / Excel) and loads it into our ledger and member records. Produce a mapping report. See docs/04-the-6-modules.md#m6.

## Preconditions (must already exist)
SOC-10, SOC-14, SOC-100.
Also required after the 2026-12 review: SOC-18 (blocks, so imported labels reconcile).
If a precondition is missing, **stop and tell me** instead of building around it.

> **Accounting periods (SOC-100 part 2):** onboarding creates periods for the current financial year
> only. Before building, decide in SOC-200's plan between two approaches. One imports history into
> earlier financial-year periods created through a dedicated import path and then closed with
> maker-checker. The other imports opening balances only, into the first `OPEN` period. See the
> impact matrix in [`SOC-100-accounting-periods.md`](../../../delivery/tasks/SOC-100-accounting-periods.md).

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: FIN-16, RES-10.

- RES-10 and FIN-16: an unmapped ledger silently drops a balance; explicit mapping is what makes Smart-Switch credible.

### Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a Tally/Excel export is parsed and loaded
- records map to our ledger and member master
- a mapping/summary report is produced
- POST /api/v1/imports returns 202 and a job; GET /api/v1/imports/{id} previews rows and errors; POST /api/v1/imports/{id}/commit needs expectedVersion and, for financial kinds, a second reviewer
- re-running the same file is a no-op because rows are keyed by source key
- commit is refused while any source ledger with a non-zero balance is unmapped (external_account_map, PUT /api/v1/imports/mappings/{system})

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.




## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
