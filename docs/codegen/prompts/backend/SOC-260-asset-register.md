# SOC-260 — Asset register

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-260** · component **Assets** · suggested sprint **Backlog** ·
size **3 point(s)** · priority **Medium**.
Added by the NoBrokerHood comparison review (items INV-01, INV-02). The reason for each item is in the
review register [`docs/reviews/nobrokerhood-comparison-changes.md`](../../../reviews/nobrokerhood-comparison-changes.md).
API shapes follow [`docs/api/conventions.md`](../../../api/conventions.md).

## Goal
Decision recorded in docs/04-the-6-modules.md: build the asset register and service schedules first; store inventory later. Add asset categories and assets (parent asset, make, model, serial, location, vendor, AMC contract, purchase date and cost, warranty, depreciation rate, status) and retire rather than delete, so service history survives. The handover pack can then include assets and warranties.

## Preconditions (must already exist)
SOC-112.
If a precondition is missing, **stop and tell me** instead of building around it.

## Design notes
- INV-04 store inventory and INV-05 asset gate pass are parked 'could' items.
- Schema changes go in a new migration with the next free version from docs/database-migrations.md (V23 or later); never edit a merged migration.

## Data model and contract (from the comparison review)
Restored from review item INV-02. Field and state names are the starting design; a change needs a reason in the review register.
- `asset_category(tenant_id, id, parent_id, name, active)`.
- `asset(tenant_id, id, parent_asset_id NULL, category_id, name, make, model, serial_no, location_label, vendor_id NULL, amc_contract_id NULL, purchased_on, purchase_cost_minor, warranty_until, depreciation_rate_bps NULL, fixed_asset_account_id NULL, status ∈ {IN_SERVICE, UNDER_REPAIR, RETIRED}, retired_on)`.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- GET/POST /api/v1/assets, PATCH /api/v1/assets/{id} and POST /api/v1/assets/{id}/retire work and are tenant-isolated
- a retired asset keeps its service history
- dates are date-only values and money is in minor units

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
