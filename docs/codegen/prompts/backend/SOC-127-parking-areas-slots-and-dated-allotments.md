# SOC-127 — Parking areas, slots and dated allotments

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-127** · component **Gate** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items PRK-02, PRK-05). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

**Design:** read [M4 gate design](../../../delivery/tasks/M4-gate-design.md) (Review deltas) first. Where it differs from
the archive, the design page wins.

## Goal
Parking disputes are common and history matters. Add parking areas (resident or visitor), slots unique per area label, and dated allotments to units with an exclusion constraint against overlap; retire rather than delete. Publish docs/api/parking.md with the allotment state diagram and an ER fragment.

## Preconditions (must already exist)
SOC-126.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- PRK-03 parking charges are a SOC-101 charge basis; PRK-04 visitor parking sessions are parked.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Do-not-copy rules
- **DNC-05:** Errors are problem+json with the real HTTP status; never a 200 response that hides a failure in the body.
- **DNC-15:** Build from Societix's own information architecture. Never copy the comparator's route names, screen names, UI text, layout, assets or branding.

## Data model and contract (from the comparison review)
Restored from review item PRK-02. Field and state names are the starting design; a change needs a reason in the review register.
- `parking_area(tenant_id, id, name, kind ∈ {RESIDENT, VISITOR}, covered, active)`.
- `parking_slot(tenant_id, id, area_id, label, vehicle_kind, capacity DEFAULT 1, status ∈ {ACTIVE, RETIRED})` with `UNIQUE (tenant_id, area_id, label)`.
- `parking_allotment(tenant_id, id, slot_id, unit_id, vehicle_id NULL, valid_during daterange)` with `EXCLUDE USING gist (tenant_id WITH =, slot_id WITH =, valid_during WITH &&)`.
- API: `GET/POST /api/v1/parking-areas`, `POST /api/v1/parking-areas/{id}/slots:bulk {prefix, from, to, vehicleKind}`, `GET/POST /api/v1/parking-allotments` and `POST /api/v1/parking-allotments/{id}/release` (committee).

## Open questions (decide before building; do not guess)
- Who may create areas and allotments (committee roles), as listed in the data model above.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- two overlapping allotments of one slot are rejected by the database
- POST /api/v1/parking-areas/{id}/slots:bulk creates slots from a prefix and number range
- retiring an area or slot with an active allotment returns 409
- docs/api/parking.md holds the ACTIVE -> RELEASED diagram and the area -> slot -> allotment -> unit/vehicle fragment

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
