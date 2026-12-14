# SOC-141 — 30-day automatic deletion of visitor data

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-141** · component **Privacy** · suggested sprint **W4** ·
size **3 point(s)** · priority **High**.

## Goal
Visitor photos and phone numbers must be hard-deleted 30 days after the visit. Driven by the scheduled jobs. The deletion itself is audited (so we can prove it happened). See glossary (DPDP).

## Preconditions (must already exist)
SOC-22, SOC-40, SOC-122.
Also required after the 2026-12 review: SOC-122 visits must record an end time (exit or expiry) for the 30-day clock.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GATE-10, PLT-13.

- GATE-10: the purge also reaches PR #32's gate_operation.visitor_name.
- PLT-13: the full data-principal rights service is SOC-143.

### Do-not-copy rules
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.
- **DNC-02:** Collect no health, quarantine or similar household data; pets, vehicles and emergency contacts only with a stated purpose and revocation.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- visitor personal data (name, phone, photo, vehicle number, notes) is deleted 30 days after the visit ends, or sooner if the society chose a shorter window
- deletion covers primary data (and is documented for backups)
- each deletion writes an audit entry
- the retention table (deleted vs kept fields) is in the task doc and docs/api/gate.md
- a society setting can shorten but never lengthen the window; an incident hold is recorded explicitly
- a restore re-applies purge records before the system goes live

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.


- MANDATORY privacy test: data that must auto-delete is actually gone; no PII in logs.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
