# SOC-222 — Assignment rules, SLA timers and escalation

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-222** · component **Helpdesk** · suggested sprint **Backlog** ·
size **5 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items HD-03). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
An SLA without a timer is a label. Add assignment rules by category (assignee may be a member, worker or vendor), SLA policies by priority with a business calendar, up to three escalation steps, explicit pauses and a visible unassigned queue. A job emits each (ticket, level) escalation once through job_run; the rule version is pinned on the ticket.

## Preconditions (must already exist)
SOC-221, SOC-23 (business calendar), SOC-51.
For WORKER and VENDOR assignees: SOC-125 and SOC-112; until they exist, only MEMBERSHIP assignees are allowed.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-09:** Opinionated defaults with a small, versioned settings registry: at most three escalation levels, about ten amenity policy fields, fixed roles plus the two named personas; no free-form ACL editor.

## Data model and contract (from the comparison review)
Restored from review item HD-03. Field and state names are the starting design; a change needs a reason in the review register.
- `assignment_rule(tenant_id, id, category_id, subcategory_id NULL, assignee_kind ∈ {MEMBERSHIP, WORKER, VENDOR}, assignee_id, version, active)`.
- `sla_policy(tenant_id, id, category_id NULL, priority, first_response_minutes, resolution_minutes, business_calendar_id, version)`.
- `escalation_step(tenant_id, policy_id, level, after_minutes, notify_membership_ids)`, at most three levels.
- `ticket_pause(tenant_id, ticket_id, reason ∈ {AWAITING_RESIDENT, AWAITING_PARTS, AWAITING_VENDOR}, from, to)`.
- Each `(ticket_id, level)` escalation is claimed once in `job_run` (SOC-23). The rule version is pinned on the ticket at creation.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a new ticket is assigned by rule or lands in GET /api/v1/tickets?assignee=none
- first-response and resolution due times follow the pinned SLA policy and pause only for a recorded reason
- each escalation level fires once per ticket even after retries
- no more than three escalation levels can be configured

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
