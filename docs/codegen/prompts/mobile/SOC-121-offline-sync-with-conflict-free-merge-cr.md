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
- GATE-10 (added 2026-12-20 from the PR #42 review): a check-in whose personal data expired on the tablet before its first accepted upload is still uploaded, in a redacted form. Today PR #32's push requires a non-blank `visitorName`, so a blanked check-in fails the whole batch. **Proposed** contract (rules in the [M4 gate design](../../../delivery/tasks/M4-gate-design.md#check-ins-that-expire-before-their-first-upload-gate-10)): the check-in carries `personalDataExpired: true` and no personal fields; the server stores it as non-personal history, sends no approval request or notification for it, and does not reject it for a stale routing version. A redacted replay of an operation already accepted with its name is the same operation, not a changed replay. A pull returns it without personal fields.

### Do-not-copy rules
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- after a long offline period, all local check-ins reach the server with zero loss, including check-ins whose personal data expired on the tablet before their first upload, which arrive without personal fields
- a push that mixes an expired, redacted check-in with normal ones accepts all of them; a redacted check-in never fails the batch, and the server neither asks the current occupants to approve it nor notifies them
- a redacted replay of an operation the server already accepted with its name counts as the same operation: nothing is duplicated, and no name is restored or kept past the window
- re-syncing the same records doesn't duplicate them
- a merge conflict resolves deterministically
- the sync protocol and a two-gate conflict are documented as sequence diagrams next to the gate API

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read society B.
- MANDATORY offline-expiry test (tablet and Testcontainers): with the network disabled, record check-in A, advance the tablet and test-server clocks together past A's retention window (or seed A with an HLC already older than the window), record check-in B, then reconnect. A and B are each accepted exactly once (a second sync adds nothing), A is stored with no visitor name and no approval request, B keeps its name and its approval request, and a later pull does not restore A's name. A second case replays A redacted after its first, named copy was accepted, and the server keeps one row with no name. A separate clock-skew case checks that a named check-in whose HLC is more than five minutes ahead of the server is still rejected.



## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
