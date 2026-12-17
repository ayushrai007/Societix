# SOC-18 — Blocks/wings in unit identity, and unit billing attributes

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-18** · component **Platform** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **High**.
Added by the NoBrokerHood comparison review (items RES-08, RES-09). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Unit labels are unique per society while the wing is free text, so two towers cannot both have flat 101 and imports cannot reconcile. Add society_block and society_unit.block_id with UNIQUE NULLS NOT DISTINCT (tenant_id, block_id, unit_label), keep a label history for bills, and add the attributes billing formulas read (unit type, super built-up area, bedrooms, intercom extension, billing address, utility meters). Follow-up of SOC-14.

## Preconditions (must already exist)
SOC-14.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Open questions (decide before building; do not guess)
- What happens to the existing free-text wing values: mapped to blocks by the migration, or kept as a label until a secretary maps them.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- two blocks can each hold a unit labelled 101; a villa society with no blocks still works
- GET/POST /api/v1/blocks and GET /api/v1/blocks/{id}/units work and are tenant-isolated
- a renamed unit keeps its earlier label in unit_label_history so issued bills keep the printed label
- unit_type, super_builtup_area_sqft, bedrooms, intercom_extension, billing_address and unit_meter are stored, and docs name which SOC-101 formula reads each
- a block has a kind (TOWER, WING, BLOCK, PHASE) and a sort_order used in lists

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
