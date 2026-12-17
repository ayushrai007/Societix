# SOC-120 — Gate app shell with local on-device storage

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-120** · component **Gate** · suggested sprint **Post-1-Jan** ·
size **3 point(s)** · priority **Highest**.

**Design:** read [M4 gate design](../../../delivery/tasks/M4-gate-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Create the React Native gate tablet app that stores visitor records in a small on-device database first (works with no internet). See docs/04-the-6-modules.md#m4. Pairs with SOC-121 for sync.

## Preconditions (must already exist)
SOC-11, SOC-122 (backend half).
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GATE-07.

- GATE-07: entry_point(name, kind PEDESTRIAN/VEHICLE/SERVICE); gate_device.entry_point_id and gate_visit.entry_point_id; guard_shift. PR #32 builds this task; record the gap there rather than on its branch.

### Do-not-copy rules
- **DNC-08:** No biometric attendance. Attendance comes from gate entries and exits; store an ID-verification outcome (who verified, when, document type, last four digits) rather than document images unless a police-verification process requires a copy.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- the app runs on a tablet and stores a check-in locally
- works with the network switched off
- local records persist across app restarts
- each gate device belongs to a named entry point, and a guard shift (device, guard, start, end) is recorded with re-authentication at handover

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read society B.



## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
