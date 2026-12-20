# SOC-16 — Member display name and optional email

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-16** · component **Platform** · suggested sprint **Backlog** ·
size **2 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items RES-02). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Neither identity_account nor society_membership has a name, so a Secretary approves a phone number. Add society_membership.display_name (required, backfilled), an optional encrypted email and name-verification fields; collect the name in the membership request; return it with the unit label in pending and managed membership responses. Follow-up of SOC-14.

## Preconditions (must already exist)
SOC-14.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- The name belongs to the membership in a society, not to the global identity.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Data model and contract (from the comparison review)
Restored from review item RES-02. Field and state names are the starting design; a change needs a reason in the review register.
- `society_membership` adds `display_name VARCHAR(120) NOT NULL` (backfilled from the application), optional `email_enc`, `name_verified_by`, and `name_verified_at`.
- Collect `displayName` (and optional `email`) in `POST /api/v1/onboarding/membership-requests`, and return them with the unit label in `PendingMembershipResponse` and `ManagedMembershipResponse`.

## Open questions (decide before building; do not guess)
- The backfill value for members whose name was never collected (for example a placeholder shown until they set one).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a membership request must carry a display name of at most 120 characters
- pending and managed membership responses include the display name and unit label
- email is optional, stored encrypted and never logged
- existing rows are backfilled and the column is NOT NULL after the migration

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
