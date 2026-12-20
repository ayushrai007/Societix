# SOC-123 — Pre-approved visitor QR passes

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-123** · component **Gate** · suggested sprint **S5** ·
size **2 point(s)** · priority **Medium**.

**Design:** read [M4 gate design](../../../delivery/tasks/M4-gate-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Residents pre-approve a guest in their app and get a QR code; the guard scans it for instant entry. Where to start: QR generation in the resident app + scan+validate in the gate app.

## Preconditions (must already exist)
SOC-122.
If a precondition is missing, **stop and tell me** instead of building around it.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GATE-04, GATE-11.

- GATE-04: the QR carries a short signed token, not the pass data; rotate the society key by kid.
- GATE-11: a delivery pass can be marked leave-at-gate.

### Do-not-copy rules
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.

## Open questions (decide before building; do not guess)
- Pass signing algorithm, key distribution to tablets, and how a pass is revoked while the tablet is offline.
- How an INVITED visit relates to a pass with max_entries greater than 1.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a resident can create a time-limited guest QR
- the guard app validates a scanned QR
- an expired/invalid QR is rejected
- visitor_pass has unit, issuer, category, validity window, max_entries, entries_used and revocation; POST /api/v1/visitor-passes (201, Idempotency-Key), POST /api/v1/visitor-passes/{id}/revoke and GET /api/v1/me/visitor-passes work
- the tablet verifies a pass offline from a signed token (pass id, unit, window, key id)
- two offline scans beyond max_entries are both recorded and the losing scan is flagged for review on sync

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
