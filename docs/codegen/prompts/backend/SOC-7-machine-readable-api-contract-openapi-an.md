# SOC-7 — Machine-readable API contract (OpenAPI) and drift check

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-7** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-10). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Publish the HTTP API as OpenAPI (springdoc or a maintained docs/api/openapi.yaml) and fail CI when an endpoint is undocumented or a shape changes without the document changing. Generate the endpoint tables in docs/api from it. Why: the review found docs-versus-code drift, and the web and mobile clients need typed contracts.

## Preconditions (must already exist)
SOC-2, SOC-4.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Follow docs/api/conventions.md for envelopes and error codes so the contract records the target shapes (PLT-01).
- This ticket adds a CI step; keep the job fast and cache the build.

## Do-not-copy rules
- **DNC-04:** One versioned API whose list parameters are domain filters plus a cursor; no second legacy surface and no UI-grid query parameters.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- the running app or the repo publishes an OpenAPI document that covers every shipped endpoint
- CI fails when an endpoint is added or changed without the contract changing (OpenAPI diff against master)
- the docs/api endpoint tables are generated from, or checked against, the contract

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
