# SOC-19 — Unit-scoped object authorization

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-19** · component **Platform** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items PLT-02). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Authorization is role plus tenant only; nothing says an owner may read B-1204's dues but not B-1205's. Add a UnitAccessPolicy in platform that resolves (membership, unit, purpose) from dated ownership and residence rows, call it from every /me/units/{unitId}/... endpoint, return 404 for units the caller cannot see, and document the matrix in docs/api/authorization.md. Follow-up of SOC-12.

## Preconditions (must already exist)
SOC-12, SOC-17.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Every resident endpoint planned by SOC-101 (dues), SOC-122 (visits), SOC-221 (tickets) and SOC-241 (bookings) uses this policy.

## Do-not-copy rules
- **DNC-06:** The tenant comes from the verified membership and token. A selected society is a server-validated session choice, never a trusted request parameter.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- UnitAccessPolicy answers VIEW_DUES, PAY, APPROVE_VISITOR, RAISE_TICKET, BOOK and VOTE from dated ownership and residence
- a unit the caller cannot see returns 404, not 403
- a reusable UnitScopeIT fixture covers owner, tenant, ex-tenant after end date, co-owner, unrelated resident and guard
- docs/api/authorization.md documents the purpose x relationship matrix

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
