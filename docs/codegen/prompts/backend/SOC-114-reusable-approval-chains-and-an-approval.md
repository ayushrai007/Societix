# SOC-114 — Reusable approval chains and an approvals inbox

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-114** · component **Treasury** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items VEN-03). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Approvals are hard-coded per workflow. Add versioned approval policies with levels, thresholds and required approvals; pin the policy version on each approval round; reject stale decisions; and give committee members one inbox of everything waiting for them. Migrate SOC-106 payouts to it first with the same default behaviour.

## Preconditions (must already exist)
SOC-106, SOC-53.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Policy subjects: PAYOUT, PURCHASE_REQUEST, PURCHASE_ORDER, VENDOR_BILL, VOUCHER, WAIVER, MOVE_REQUEST.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-09:** Opinionated defaults with a small, versioned settings registry: at most three escalation levels, about ten amenity policy fields, fixed roles plus the two named personas; no free-form ACL editor.

## Data model and contract (from the comparison review)
Restored from review item VEN-03. Field and state names are the starting design; a change needs a reason in the review register.
- `approval_policy(tenant_id, id, subject ∈ {PAYOUT, PURCHASE_REQUEST, PURCHASE_ORDER, VENDOR_BILL, VOUCHER, WAIVER, MOVE_REQUEST}, min_amount_minor, max_amount_minor NULL, version)`.
- `approval_level(policy_id, position, eligible_roles[], eligible_membership_ids[], required_approvals)` (include `tenant_id` for RLS and composite tenant FKs per `PLT-23`).
- `approval_round(tenant_id, id, subject, subject_id, subject_version, policy_version, status)`.
- `approval_decision(round_id, level, actor_membership_id, decision, comment, UNIQUE(round_id, level, actor_membership_id))` (include `tenant_id` for RLS and composite tenant FKs per `PLT-23`).
- Rules: maker can never approve; an amount above a threshold adds a level.
- API: `GET /api/v1/approvals/inbox` (all pending items for the caller across modules) and `POST /api/v1/approvals/{roundId}/decisions {level, decision, expectedVersion}`. Migrate `SOC-106` payouts to it first with the same default behaviour.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- approval_policy, approval_level, approval_round and approval_decision exist; the maker can never approve
- an amount above a policy threshold adds a level; a changed subject reopens approval
- GET /api/v1/approvals/inbox lists pending items for the caller across modules
- POST /api/v1/approvals/{roundId}/decisions with a stale expectedVersion returns 409
- SOC-106 payouts run through the engine with unchanged default behaviour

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
