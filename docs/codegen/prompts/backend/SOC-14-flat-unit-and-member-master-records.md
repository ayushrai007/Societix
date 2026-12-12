# SOC-14 — Flat/Unit and Member master records

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-14** · component **Platform** · suggested sprint **W2** ·
size **5 point(s)** · priority **Highest**.

## Goal
Create society-scoped unit records and link residents to units through membership onboarding. Proposed units become canonical only when membership approval succeeds; store owner/tenant occupancy separately from authorization roles. The staged SOC-14 work adds the schema first, then approval integration, then Secretary lifecycle operations.

## Preconditions (must already exist)
SOC-10, SOC-11, SOC-12, SOC-13.
If a precondition is missing, **stop and tell me** instead of building around it.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- resident requests identify an existing unit or propose unit details and record OWNER/TENANT occupancy
- approval creates proposed units and active occupancy with the membership; rejection creates neither
- Secretary lifecycle operations preserve ended occupancy history
- all unit, application, and occupancy records have forced, fail-closed RLS and cross-tenant tests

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
