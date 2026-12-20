# SOC-24 — Event type registry: no event without a consumer

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-24** · component **Platform** · suggested sprint **Backlog** ·
size **2 point(s)** · priority **Highest**.
Added by the NoBrokerHood comparison review (items PLT-08). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
OutboxEventProcessor throws for an event type with no handler, so treasury.payout.* events on master (and 13 new types in PR #39) retry until parked. Add an EventTypeRegistry where each type declares schema version, owner module and consumers, or an explicit AUDIT_ONLY marker the processor acknowledges. Follow-up of SOC-20/21.

## Preconditions (must already exist)
SOC-20, SOC-21.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Land this before PR #39 merges, so its events are registered rather than parked.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- every emitted event type is registered with its owner and consumers or AUDIT_ONLY
- a unit test fails when code emits an unregistered type or the registry and docs/api/events.md differ
- treasury.payout.requested, .approved and .executed are AUDIT_ONLY until SOC-111 adds consumers and are no longer parked; treasury.payout.submitted is never AUDIT_ONLY (it is the hand-off to the payment aggregator) and keeps retrying, then is parked, until SOC-111 adds its handler
- platform.membership.claims.sync is documented in docs/api/events.md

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
