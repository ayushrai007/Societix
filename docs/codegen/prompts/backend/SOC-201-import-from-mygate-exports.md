# SOC-201 — Import from MyGate exports

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-201** · component **Migration** · suggested sprint **S10** ·
size **2 point(s)** · priority **Low**.

## Goal
Add an importer for a competitor (MyGate) export - residents, vehicles, visitor history - so switching societies don't re-enter residents. Where to start: a MyGate format adapter reusing the SOC-200 pipeline.

## Preconditions (must already exist)
SOC-200.
Also required after the 2026-12 review: SOC-126 (vehicle register), SOC-200 job model and retained source data.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: RES-10, PRK-01.

- PRK-01: without the register this task cannot meet its acceptance criteria.
- Leftover source data is kept the same way as in SOC-200 ([import plan](../../../delivery/tasks/SOC-200-history-import.md)): same store, access rules and SOC-143 coverage. The exception is visitor personal data, which is removed from the records and from the stored copy of the file at the 30-day limit.

### Do-not-copy rules
- **DNC-02:** Collect no health, quarantine or similar household data; pets, vehicles and emergency contacts only with a stated purpose and revocation. Drop such fields instead of retaining them.
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a MyGate export imports residents and vehicles
- duplicates are detected, not doubled
- unmapped resident, unit and vehicle fields are reported and retained under SOC-200's source-data rules, not silently dropped
- vehicles import into the vehicle register with masked display and the uniqueness rule
- visitor personal data is never kept beyond 30 days after the visit ended (or after arrival, when no end is recorded), in imported records, retained records or the stored file; the report counts what was dropped

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.




## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
