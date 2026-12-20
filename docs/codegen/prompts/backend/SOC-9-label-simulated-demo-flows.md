# SOC-9 — Label simulated demo flows

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-9** · component **Platform** · suggested sprint **Backlog** ·
size **1 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-21). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
The root demo page shows success for payment, vote, invitation and AI flows without any API call and keeps lead-form contacts in local storage. Add a visible 'Demo - simulated' label to simulated flows, remove the local lead capture (or send it to a real, consented endpoint), and add the rule 'a success state is shown only from a server response' to the web-app spec.

## Preconditions (must already exist)
none.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- The demo files are index.html and app.js at the repository root.

## Do-not-copy rules
- **DNC-01:** No advertising, tracking or cross-selling in transactional or governance flows; Societix earns by subscription.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- every simulated flow in the demo is visibly labelled as simulated
- the demo stores no personal data in local storage
- the web-app spec states that success is shown only from confirmed server state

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
