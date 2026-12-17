# SOC-50 — Align the code with the API conventions

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-50** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items PLT-01). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
docs/api/conventions.md is now the single active conventions document. Bring shipped endpoints to its Target rules: no bare-array lists, one error catalogue with traceId, expectedVersion on state changes, Idempotency-Key replay returning the original status, and a recorded decision on unknown JSON fields.

## Preconditions (must already exist)
SOC-12.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Do this before gate, helpdesk and amenities add new endpoints, so they start on one shape.

## Do-not-copy rules
- **DNC-04:** One versioned API whose list parameters are domain filters plus a cursor; no second legacy surface and no UI-grid query parameters.
- **DNC-05:** Errors are problem+json with the real HTTP status; never a 200 response that hides a failure in the body.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- audit log and membership lists return {items, nextCursor} (or the capped offset shape), never a bare array
- problem responses carry SOC-<status>-<SLUG> codes from one catalogue and a traceId
- a replayed create with the same Idempotency-Key returns the original status and body (the payout replay no longer returns 201 twice with different meaning)
- unknown JSON fields are rejected (or the decision to ignore them is recorded in conventions.md) and covered by a contract test
- every state-changing command takes expectedVersion and returns 409 on a stale version

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY idempotency test for every create or command that can be retried: a repeated call causes no duplicate effect.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
