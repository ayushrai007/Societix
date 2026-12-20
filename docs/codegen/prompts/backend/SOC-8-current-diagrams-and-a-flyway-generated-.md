# SOC-8 — Current diagrams and a Flyway-generated ERD

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-8** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items PLT-12). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Create an active docs/diagrams/ set: a context and container view (no broker, Firebase), an ERD generated from the Flyway migrations by a script and split per module, and sequences for onboarding/approval/claims sync, payout maker-checker-execute, outbox dispatch and retry, and audit verification. Commit the HTML source of the rendered PDFs or drop the PDFs. Why: the only ERD shows tables that do not exist.

## Preconditions (must already exist)
SOC-5.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Module state diagrams named by GATE-14, HD-06, AMN-06, PRK-05, VEN-04 and GOV-09 live with their module API pages; link them from docs/diagrams/README.md.
- The archive ERD in docs/archive/03-data-model.md is already marked historical by the review PR.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- docs/diagrams/ holds the context/container view and the four sequences, each naming the shipped tables and endpoints
- an ERD is generated from the migrations by a committed script and regenerating it on master gives no diff
- every archive diagram is labelled historical, and the rendered PDFs can be regenerated from committed sources or are removed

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
