# SOC-167 — Non-binding polls

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-167** · component **Governance** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items GOV-05). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Design:** read [M2 governance design](../../../delivery/tasks/M2-governance-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Committees run many small opinion checks, and the SOC-162 machinery is wrong for them. Add polls with options, audience, one response per member or unit, open and close times and result visibility, each labelled non-binding in the API and UI.

## Preconditions (must already exist)
SOC-17.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Data model and contract (from the comparison review)
Restored from review item GOV-05. Field and state names are the starting design; a change needs a reason in the review register.
- `poll(tenant_id, id, question, options jsonb, audience, one_response_per ∈ {MEMBER, UNIT}, opens_at, closes_at, results_visibility ∈ {LIVE, AFTER_CLOSE, COMMITTEE_ONLY}, status)`.
- `poll_response(tenant_id, poll_id, respondent_key, option, responded_at, UNIQUE(tenant_id, poll_id, respondent_key))`.
- Every poll is labelled `"non-binding"` in the API and UI and never uses the ballot, quorum, or tally machinery.
- API: `POST /api/v1/polls`, `POST /api/v1/polls/{id}/responses`, `GET /api/v1/polls/{id}/results`.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/polls, POST /api/v1/polls/{id}/responses and GET /api/v1/polls/{id}/results work
- a second response by the same respondent key is rejected
- every poll is labelled non-binding and can never be used as a resolution
- results_visibility is LIVE, AFTER_CLOSE or COMMITTEE_ONLY, and one_response_per is MEMBER or UNIT

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read or write society B.
- MANDATORY idempotency test for every create or command that can be retried: a repeated call causes no duplicate effect.

## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
