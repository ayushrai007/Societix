# SOC-54 — Every Location header resolves

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-54** · component **Platform** · suggested sprint **Backlog** ·
size **1 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-09). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
POST /api/v1/societies returns a Location with no matching GET. Add GET /api/v1/societies/{id} (platform admin, or a member of that society) and a MockMvc test that follows every 201 Location header. The payout detail GET is delivered by SOC-111.

## Preconditions (must already exist)
SOC-10.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes

## Do-not-copy rules
- **DNC-06:** The tenant comes from the verified membership and token. A selected society is a server-validated session choice, never a trusted request parameter.

## Open questions (decide before building; do not guess)
- The generic Location test must exclude POST /api/v1/payouts until SOC-111 adds GET /api/v1/payouts/{id}, or SOC-111 must come first.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET /api/v1/societies/{id} works for a platform admin and for a member of that society and returns 404 otherwise
- a generic test follows the Location of every 201 response and fails when it does not resolve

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
