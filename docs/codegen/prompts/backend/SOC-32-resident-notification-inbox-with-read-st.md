# SOC-32 — Resident notification inbox with read state

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-32** · component **Platform** · suggested sprint **Backlog** ·
size **2 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-05). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
resident_notification is written for every in-app notification, but it has no read column and no GET endpoint, so residents cannot see their inbox. Add read_at (column-level UPDATE grant), a deep link (resource type and id, not a URL) and the inbox endpoints. Follow-up of SOC-30.

## Preconditions (must already exist)
SOC-30.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Data model and contract (from the comparison review)
Restored from review item PLT-05. Field and state names are the starting design; a change needs a reason in the review register.
- `resident_notification` adds `read_at` (with a column-level UPDATE grant for the runtime role) and `deep_link` (resource type and ID, never a URL).
- API: `GET /api/v1/me/notifications?cursor&unread=true`, `GET /api/v1/me/notifications/unread-count`, `POST /api/v1/me/notifications/{id}/read`, `POST /api/v1/me/notifications/read-all`.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET /api/v1/me/notifications?cursor&unread=true returns only the caller's notifications in keyset pages
- GET /api/v1/me/notifications/unread-count, POST /api/v1/me/notifications/{id}/read and POST /api/v1/me/notifications/read-all work and are idempotent
- the runtime role may update only read_at; a resident cannot read or mark another resident's notification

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
