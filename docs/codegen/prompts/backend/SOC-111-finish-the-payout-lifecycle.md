# SOC-111 — Finish the payout lifecycle

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-111** · component **Treasury** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items FIN-11). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Payouts are merged but cannot complete: their events have no consumer, there is no way to reject, cancel or record a failure, and a checker cannot list payouts awaiting approval. Add REJECTED, CANCELLED, FAILED and RETURNED with reversal journals, list and detail GETs, a provider inbox keyed by (provider, merchant_ref, event_id), and a reconciliation case for a provider success in a closed period. Follow-up of SOC-106.

## Preconditions (must already exist)
SOC-106, SOC-24, SOC-100 part 2.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-03:** Never delete a posted ledger entry or voucher. Corrections are reversals or adjustments in an open period; closed periods are sealed.

## Data model and contract (from the comparison review)
Restored from review item FIN-11. Field and state names are the starting design; a change needs a reason in the review register.
- `vendor_payout.status` adds `REJECTED`, `CANCELLED`, `FAILED`, and `RETURNED` in a new migration (V23 or later).
- Provider inbox table: `payout_provider_event(provider, merchant_ref, event_id, digest, received_at, UNIQUE(provider, merchant_ref, event_id))` (include `tenant_id` for RLS if tenant-scoped; provider lookup binds tenant context cleanly).
- API: `GET /api/v1/payouts?status&cursor` and `GET /api/v1/payouts/{id}` (with action history).

## Open questions (decide before building; do not guess)
- The provider callback path and how its signature is verified.
- The exact reject and cancel endpoints and roles.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET /api/v1/payouts?status&cursor and GET /api/v1/payouts/{id} (with action history) work for treasurer, committee and auditor
- a checker can reject with a reason; a maker can cancel before approval; FAILED and RETURNED post reversal journals
- provider callbacks are stored once per (provider, merchant_ref, event_id) and replays are no-ops
- a provider success for a payout in a closed period opens a reconciliation case instead of failing
- treasury.payout.submitted has a consumer (never AUDIT_ONLY) and parked or SUBMITTED payouts are replayed to it; every other treasury.payout.* event has a consumer or the AUDIT_ONLY marker; docs/api/payouts.md and events.md are updated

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
