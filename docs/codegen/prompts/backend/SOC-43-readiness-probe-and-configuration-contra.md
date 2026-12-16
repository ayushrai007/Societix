# SOC-43 — Readiness probe and configuration contract

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-43** · component **Platform** · suggested sprint **Backlog** ·
size **2 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-17). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
/health and /actuator/health report overall health only. There is no readiness group, and Firebase, notification providers and outbox lag are not covered. The metrics access rule shares the society-creation switch. Add a readiness group (migrations applied, Redis, Firebase Admin, notification providers with a visible UNAVAILABLE state, outbox lag), separate the metrics flag, and document every flag in docs/standards/configuration.md. Follow-up of SOC-41.

## Preconditions (must already exist)
SOC-41.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- /actuator/health/readiness reports DOWN when migrations, Redis or Firebase Admin are not ready and reports provider UNAVAILABLE states
- metrics access has its own flag, independent of societix.security.society-creation-enabled (SOCIETIX_SOCIETY_CREATION_ENABLED)
- docs/standards/configuration.md lists every configuration flag with default and effect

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
