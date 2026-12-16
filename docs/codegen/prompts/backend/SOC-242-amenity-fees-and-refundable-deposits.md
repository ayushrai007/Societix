# SOC-242 — Amenity fees and refundable deposits

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-242** · component **Amenities** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items AMN-04). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Keep amenity money inside the same auditable books. Confirmation raises an ad-hoc invoice with a fee line (income) and a deposit line (account 2400 Refundable deposits from members); completion releases the deposit through a refund or a credit to the member's advance; cancellation follows the policy's refund schedule.

## Preconditions (must already exist)
SOC-241, SOC-101, SOC-107.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes

## Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a paid booking raises one ad-hoc invoice with fee and deposit lines
- releasing a deposit posts a balanced journal from the deposit liability
- cancelling after payment yields exactly one booking state and one refund or an assigned dispute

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
