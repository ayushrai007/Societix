# SOC-33 — Message classes, quiet hours, digest and a READ delivery state

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-33** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PLT-15, GOV-02). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Notifications have no message class or quiet hours, and a WhatsApp or SMS read callback is stored as DELIVERED (master behaviour carried by PR #38 and PR #41). Add message_class to notification.requested, defer non-urgent sends in society quiet hours, batch COMMUNITY messages into a daily digest unless the member opts in, and, if GOV-02 is accepted (proposed, not decided yet), record READ as its own state with explicit precedence for late callbacks. Follow-up of SOC-31.

## Preconditions (must already exist)
SOC-31, SOC-53.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- GOV-02 needs this state for statutory proof; keep delivered_at and read_at separate.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-10:** Only the committee sends notices. Vendors never message residents through Societix.

## Open questions (decide before building; do not guess)
- Where a member's instant-delivery (no digest) choice is stored.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- notification.requested carries message_class EMERGENCY, ACTION_REQUIRED, TRANSACTIONAL or COMMUNITY
- non-urgent sends wait for the end of society quiet hours (default 22:00-07:00); EMERGENCY is never delayed
- if GOV-02 is accepted, a READ callback is stored as READ with read_at; state precedence is READ > DELIVERED > FAILED > SENT > ACCEPTED > UNKNOWN and a late lower-precedence callback never overwrites a higher state
- docs/api/events.md documents the class x channel matrix
- a failed callback after SENT is stored as FAILED and starts the fallback; after ACCEPTED it does the same, and it never replaces DELIVERED or READ
- if GOV-02 is accepted, the V14 status check on notification_delivery_attempt, which does not allow READ, is extended in a new migration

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
