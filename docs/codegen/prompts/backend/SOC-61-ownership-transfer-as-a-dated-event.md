# SOC-61 — Ownership transfer as a dated event

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-61** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items RES-06). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Changing an owner today means suspending one membership and approving another with no link between them, so the old owner's arrears could silently move to the buyer. Add an ownership-transfer command that ends the old unit_ownership rows, starts new ones on the effective date, keeps earlier invoices on the old payer, and is recorded in the audit chain.

## Preconditions (must already exist)
SOC-17, SOC-101.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Transfer fees and share-certificate updates are follow-ups (inferred).
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- POST /api/v1/units/{id}/ownership-transfers {fromMembershipIds, toMembershipIds, shares, effectiveOn, deedReference, documentIds} ends and starts ownership on the effective date
- invoices issued before the effective date stay with the old liable payer
- the transfer writes an audit entry and is tenant-isolated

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
