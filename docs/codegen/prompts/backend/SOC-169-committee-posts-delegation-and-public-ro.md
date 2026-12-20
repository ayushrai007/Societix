# SOC-169 — Committee posts, delegation and public roster

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-169** · component **Governance** · suggested sprint **Backlog** ·
size **2 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items GOV-03). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Design:** read [M2 governance design](../../../delivery/tasks/M2-governance-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
PR #39 adds committee terms and seats with SECRETARY, TREASURER and COMMITTEE_MEMBER roles, but no post titles such as Chairman or Joint Secretary and no leave cover. Add post_title separate from the access role, a dated delegation for leave cover, and a member-readable roster. Do it in PR #39 if possible; otherwise this ticket carries it. Follow-up of SOC-164.

## Preconditions (must already exist)
SOC-164.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-09:** Opinionated defaults with a small, versioned settings registry: at most three escalation levels, about ten amenity policy fields, fixed roles plus the two named personas; no free-form ACL editor.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a seat carries a free-text post title separate from its access role
- a dated delegation grants a role for a period with a reason and is audited
- GET /api/v1/committee returns current seats to all members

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
