# SOC-121 — Offline sync with conflict-free merge (CRDT)

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-121** · component **Gate** · suggested sprint **S4** ·
size **5 point(s)** · priority **High**.

> **Hard internals:** the [M4 gate design](../../../delivery/tasks/M4-gate-design.md) comes first. The archived
> [deep-dive](../../../archive/deep-dives/dd-02-offline-gate-crdt.md) gives algorithm background only; where they differ, the design page wins.

**Design:** read [M4 gate design](../../../delivery/tasks/M4-gate-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
When the internet returns, the tablet syncs local changes up and server changes down, merging deterministically (operation IDs, HLC, cursor). The server ingest is idempotent. Read M4 gate design first (PR #32 sync protocol); the archived offline-gate deep-dive gives algorithm background only where they do not differ; most of this task is wiring the sync layer.

## Preconditions (must already exist)
SOC-120.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GATE-14, GATE-10.

- GATE-14: the archive state diagram assumed local-only decisions; resident approval needs the network. Updated diagrams are in docs/delivery/tasks/M4-gate-design.md until docs/api/gate.md ships with PR #32.
- GATE-10: the tablet's SQLite operation log holds visitor names, including check-ins pulled from other devices. They expire on the tablet by the society's retention window even while offline, and a pull never restores a purged name (SOC-141 acceptance criteria).

### Do-not-copy rules
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- after a long offline period, all local check-ins reach the server with zero loss
- re-syncing the same records doesn't duplicate them
- a merge conflict resolves deterministically
- the sync protocol and a two-gate conflict are documented as sequence diagrams next to the gate API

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
