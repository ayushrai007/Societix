# SOC-220 — Helpdesk module owns tickets

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-220** · component **Helpdesk** · suggested sprint **Backlog** ·
size **2 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items HD-01). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
PR #39 builds ticket and ticket_event inside governance because no other ticket owned them. Complaints are daily resident value, and Modulith boundaries are hard to move later. Move the tables and /api/v1/tickets into a helpdesk module that exposes a named interface (helpdesk::open-tickets) for the handover pack. Cheapest inside PR #39 before merge (same migration, different package); otherwise this ticket does it.

## Preconditions (must already exist)
SOC-164.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes

## Do-not-copy rules
- **DNC-16:** Breadth follows the shared records: household and units, then periods and books, then billing and receipts, then gate on units, then notices. Voting and AI follow once the electorate and invoices exist.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a helpdesk module owns ticket, ticket_event and /api/v1/tickets
- governance reads open tickets only through the named interface; ModularityTest passes
- docs/04-the-6-modules.md describes helpdesk as an operations module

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
