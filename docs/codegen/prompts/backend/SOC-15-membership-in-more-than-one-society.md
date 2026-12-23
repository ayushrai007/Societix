# SOC-15 — Membership in more than one society

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-15** · component **Platform** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items RES-01). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Today one identity can hold only one active society membership (V9 unique index) and custom claims carry one tenantId. Allow one person to belong to several societies: swap the index to (tenant_id, identity_id), keep the Firebase token society-agnostic (or a memberships claim map) and add a server-validated society selection. Do this before production data exists. Follow-up of SOC-11.

## Preconditions (must already exist)
SOC-11, SOC-12, SOC-13, SOC-14.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Migration order from the review: bind every read to the selected society first, then backfill, then swap the index; keep a read-only rollback path.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-06:** The tenant comes from the verified membership and token. A selected society is a server-validated session choice, never a trusted request parameter.

## Open questions (decide before building; do not guess)
- Token design: a society-scoped token, a server-side society selection, or a claims map. Decide and record it in docs/api/request-tenancy.md; the request parameter is never trusted (DNC-06).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- one identity can hold an approved membership in two societies; the second application no longer returns 409
- POST /api/v1/session/society selects a society that MembershipAuthorizationFilter validates against the current approved membership and authorizationVersion; an unselected or unapproved society is denied
- GET /api/v1/me/memberships lists each society with its roles and unit links
- a two-society integration test switches society, loses access to one unit and keeps its original bills; cross-tenant isolation still holds
- docs/api/membership-onboarding.md and docs/api/request-tenancy.md describe choosing a society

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
