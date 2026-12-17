# SOC-240 — Amenity resources, slots and versioned policy

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-240** · component **Amenities** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items AMN-01, AMN-02). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Amenities are absent from every Societix document although they are the most-used resident feature after gate and dues in most societies (inferred). Decision recorded in docs/04-the-6-modules.md: ship exclusive-slot booking with optional approval and fee after billing and receipts. Add amenity, amenity_unit (court 1, court 2), weekly slot templates, a versioned policy of about ten fields, and closures; store slot times as local time plus the society zone.

## Preconditions (must already exist)
SOC-23, SOC-53.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-09:** Opinionated defaults with a small, versioned settings registry: at most three escalation levels, about ten amenity policy fields, fixed roles plus the two named personas; no free-form ACL editor.
- **DNC-11:** Never restrict essential services for defaulters (gate entry, visitor approval for the household, emergency features, notices, the member's own statements and dispute tools). Only discretionary amenities may be restricted, and only where a bylaw says so, with the bylaw reference recorded.

## Data model and contract (from the comparison review)
Restored from review item AMN-02. Field and state names are the starting design; a change needs a reason in the review register.
- `amenity(tenant_id, id, name, location, kind ∈ {EXCLUSIVE, SHARED_CAPACITY}, active)`.
- `amenity_unit(tenant_id, amenity_id, id, label)` (for example court 1 and court 2).
- `amenity_slot_template(tenant_id, amenity_id, weekday, local_start, duration_minutes, capacity)`; times are local time plus the society's zone (SOC-23).
- `amenity_policy(tenant_id, amenity_id, version, advance_days, max_per_unit_per_period, approval_required, fee_minor, deposit_minor, guest_allowed, guest_fee_minor, cooldown_minutes, rules_text, restriction_bylaw_reference NULL, valid_during)`; `restriction_bylaw_reference` names the bylaw behind any restriction (DNC-11).
- `amenity_closure(tenant_id, amenity_id, from, to, reason)`.
- API: `GET/POST /api/v1/amenities`, `POST /api/v1/amenities/{id}/units`, `/slot-templates`, `/policies` and `/closures` (committee).

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a committee member defines an amenity, its units, slot templates and a policy version
- a booking keeps the policy version it was made under
- the policy has at most about ten fields; closures block availability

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
