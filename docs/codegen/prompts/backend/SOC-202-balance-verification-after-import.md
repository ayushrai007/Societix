# SOC-202 — Balance verification after import

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-202** · component **Migration** · suggested sprint **S11** ·
size **3 point(s)** · priority **Medium**.

## Goal
After import, check the imported history against the source totals and flag any mismatch line-by-line so the Treasurer trusts the numbers. Never silently drop a discrepancy.

## Preconditions (must already exist)
SOC-200.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: FIN-16, FIN-01.

- FIN-16 and FIN-01 Delta 2.
- FIN-01 Delta 3 (decided 2026-12-15): the full transaction history is imported, so verify it over time, not only one set of balances. See the [import plan](../../../delivery/tasks/SOC-200-history-import.md).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- imported totals are compared to source totals
- any variance is flagged line-by-line
- a zero-variance import is marked verified
- totals are compared per mapped account (external_account_map) at the export's starting date, at every period end the source can report, and at the last imported date
- the imported earlier periods cannot be closed until the import is marked verified, and are then closed with maker-checker

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.




## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
