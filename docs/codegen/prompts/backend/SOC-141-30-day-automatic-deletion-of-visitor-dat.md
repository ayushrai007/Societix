# SOC-141 — 30-day automatic deletion of visitor data

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-141** · component **Privacy** · suggested sprint **W4** ·
size **3 point(s)** · priority **High**.

**Design:** read [M5 privacy design](../../../delivery/tasks/M5-privacy-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Visitor photos and phone numbers must be hard-deleted 30 days after the visit. Driven by the scheduled jobs. The deletion itself is audited (so we can prove it happened). See glossary (DPDP).

## Preconditions (must already exist)
SOC-22, SOC-40, SOC-122.
Also required after the 2026-12 review: SOC-122 visits must record an arrival time and an end time (exit, denial, expiry or revocation) for the 30-day clock.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GATE-10, PLT-13.

- GATE-10: the purge also reaches PR #32's gate_operation.visitor_name.
- GATE-10: PR #32 also keeps visitor names in the gate tablet's encrypted SQLite operation log, including check-ins pulled from other devices. Those copies expire on the tablet by the same window even while offline, and a reconnect never restores a purged name (the server sends no personal fields past the window).
- GATE-10 (added 2026-12-20 from the PR #42 review): a check-in can pass the retention window before its first accepted upload, for example after a long outage. The tablet must not delete it, because that loses the check-in, and must not send it with a blank name, because PR #32's push rejects the whole batch. It removes the personal fields, marks the operation as expired and keeps it queued with its operation ID, HLC, visit, unit, routing version and guard. The upload carries it without personal fields and the server keeps it as non-personal history. The sync contract is in SOC-121 and the [M4 gate design](../../../delivery/tasks/M4-gate-design.md#check-ins-that-expire-before-their-first-upload-gate-10).
- GATE-10: a guard can forget to record an exit, so the clock must not depend on one. If no end is recorded within 24 hours of arrival (**Proposed** default; the team can change it), the daily job closes the visit and the clock starts from the arrival time.
- PLT-13: the full data-principal rights service is SOC-143.

### Do-not-copy rules
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.
- **DNC-02:** Collect no health, quarantine or similar household data; pets, vehicles and emergency contacts only with a stated purpose and revocation.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- visitor personal data (name, phone, photo, vehicle number, notes) is deleted 30 days after the visit ends (or after arrival, when no end is recorded), or sooner if the society chose a shorter window
- deletion covers primary data (and is documented for backups)
- each deletion writes an audit entry
- the retention table (deleted vs kept fields) is in the task doc and docs/api/gate.md
- a society setting can shorten but never lengthen the window; an incident hold is recorded explicitly
- a restore re-applies purge records before the system goes live
- a visit with no recorded end is closed by the daily job 24 hours after arrival (proposed default; the team can change it), and its personal data is deleted no later than 30 days after arrival
- the gate tablet removes the personal fields of every locally stored operation (including check-ins pulled from other devices) whose visit is past the society's retention window, using the device clock and the last server time, even while offline; an operation the server has accepted, or one pulled from the server, may be deleted whole, but one the server has not yet accepted is never deleted: it keeps its non-personal fields, is marked as expired and stays queued for upload; a test runs with the network disabled
- a check-in that expires before its first accepted upload reaches the server exactly once, without personal fields, under its original operation ID and HLC (sync contract in SOC-121)
- on reconnect the server never sends personal fields for a visit past retention, so a pull cannot restore a purged name; pulled operations carry personal fields only while within the window
- the server purge covers gate_operation.visitor_name (PR #32, V18)

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.


- MANDATORY privacy test: data that must auto-delete is actually gone; no PII in logs.
- MANDATORY offline-expiry test: with the network disabled, record check-in A, advance the tablet and test-server clocks together past A's retention window (or seed A with an HLC already older than the window), record check-in B, then reconnect. A and B are each accepted exactly once (a second sync adds nothing), A reaches the server and stays on the tablet without its name, B keeps its name, and a later pull does not restore A's name. A separate clock-skew case checks that a named check-in whose HLC is more than five minutes ahead of the server is still rejected.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
