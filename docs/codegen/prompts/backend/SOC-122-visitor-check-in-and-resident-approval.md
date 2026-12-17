# SOC-122 — Visitor check-in and resident approval

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-122** · component **Gate** · suggested sprint **W3** ·
size **3 point(s)** · priority **High**.

**Design:** read [M4 gate design](../../../delivery/tasks/M4-gate-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Core gate flow: guard logs a visitor, resident gets a notification to approve/deny. Must complete the local check-in in under 1.5 seconds even offline.

## Preconditions (must already exist)
SOC-12, SOC-13, SOC-30 (backend half); SOC-120, SOC-121 (tablet half).
SOC-14 must also be complete through its unit-schema, membership-to-unit approval, and unit-directory
slices, so approved resident memberships can be resolved to their approved units and occupancy mappings.
If a precondition is missing, **stop and tell me** instead of building around it.

If SOC-122 adds tenant-owned tables, use migration V18 after SOC-40 V15, SOC-14 V16, and SOC-100 part 2 V17.
Recheck `docs/database-migrations.md` before implementation in case the sequence has changed.

## Review deltas (NoBrokerHood comparison, 2026-12)
These change or add to the design for this task. Reason and priority for each item: the review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md). Items: GATE-01, GATE-02, GATE-03, GATE-11, GATE-12, GATE-14.

- PR #32 already addresses visits to society_unit, fans the request out to current occupants and lets the first decision win; it uses V18. Remaining GATE-01 work: gate_visit states, exit, expiry, entry point, committee list.
- GATE-03: gate_policy(approval_timeout_seconds, on_timeout, delivery_default, quiet_hours). Approval needs the network; only pre-approved passes and staff passcodes decide locally.
- GATE-11: delivery_preference and parcel(carrier, received_by_guard, received_at, collected_by, collected_at); PUT /api/v1/me/delivery-preference, POST /api/v1/gate/parcels/{id}/collect.
- GATE-14: the visit lifecycle and sync sequence diagrams are in docs/delivery/tasks/M4-gate-design.md (Diagrams) until docs/api/gate.md ships with PR #32; they move there then.
- GATE-10 retention applies to every personal field this task stores (see SOC-141).

### Do-not-copy rules
- **DNC-08:** No biometric attendance. Attendance comes from gate entries and exits; store an ID-verification outcome (who verified, when, document type, last four digits) rather than document images unless a police-verification process requires a copy.
- **DNC-12:** Gate personal data is kept at most 30 days after the visit ends or, when no end is recorded, after arrival. A society may choose a shorter window, never a longer one; an incident hold is recorded explicitly.
- **DNC-06:** The tenant comes from the verified membership and token. A selected society is a server-validated session choice, never a trusted request parameter.

## Data model and contract (from the comparison review)
Restored from review item GATE-01. Field and state names are the starting design; a change needs a reason in the review register.
- `gate_visit(tenant_id, id, unit_id, category, entry_point_id, state, version, invited_by_membership_id NULL, pass_id NULL, expected_from, expected_until, arrived_at, decided_at, exited_at, created_by_device_id)`; `state` as in the acceptance criteria.
- `gate_visit_event(tenant_id, visit_id, device_id, device_seq, event_uuid, kind, observed_at, received_at, actor_membership_id)` with `UNIQUE (tenant_id, event_uuid)` and `UNIQUE (tenant_id, device_id, device_seq)`. PR #32's `operationId` and HLC stay the event identity.
- `invited_by_membership_id` records the resident who invited the visitor; `pass_id` links a visit made from a pre-approved pass (SOC-123).
- Overstay: an `ADMITTED` visit past `expected_until` (or past the society's default stay) is flagged as overstaying; the committee list can filter on it.
- Resident list: `GET /api/v1/me/visits?cursor` returns `{items, nextCursor}` for the caller's units. `GET /api/v1/gate/visits` is the committee list only.

## Open questions (decide before building; do not guess)
- gate_policy: the default approval timeout, who may edit it, and whether it is its own table or a SOC-53 setting.
- Who the committee member on duty is: there is no duty roster yet.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- guard can log a visitor with p95 under 1.5 s from scan to on-screen decision on the local path, on the reference device with N passes cached (docs/standards/nfr.md)
- resident receives an approve/deny notification when online
- visitor record is stored and later synced
- a visit moves through INVITED, ARRIVED, AWAITING_HOST, ADMITTED, DENIED, TIMED_OUT, EXPIRED, REVOKED and EXITED; POST /api/v1/gate/visits/{id}/exit records the exit
- every visit has a category (GUEST, DELIVERY, CAB, SERVICE_PROVIDER, DAILY_HELP, STAFF, CONTRACTOR, OTHER) and an entry mode; GUARD_OVERRIDE needs a reason code
- an unanswered approval follows the society gate_policy (DENY, ESCALATE_TO_COMMITTEE_ON_DUTY or GUARD_DECIDES_WITH_REASON); no response never becomes permission and the final actor is recorded
- committee can list visits by unit, state and date (GET /api/v1/gate/visits?unitId&state&from&to&cursor)
- tests cover an interrupted sync, a duplicated device event, a shift change, clock skew and host do-not-disturb
- a unit's delivery preference (ASK, LEAVE_AT_GATE, ALLOW_TO_DOOR) skips the prompt, and parcels left at the gate have a handover log
- a resident lists their unit's visits at GET /api/v1/me/visits?cursor ({items, nextCursor}); GET /api/v1/gate/visits is the committee list and never the resident one; each visit records its inviter and, when made from a pass, the pass

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.
- MANDATORY tenancy-isolation test: a new society-owned table must prove society A cannot read society B.



## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.
