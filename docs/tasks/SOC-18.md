# SOC-18 — Blocks/wings in unit identity, and unit billing attributes

Merge state: **Open**, not merged. Owner: Shree. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-50 (#50); migration V28.

## What was built

- **V28** adds `society_block` (name, kind `TOWER`/`WING`/`BLOCK`/`PHASE`, `sort_order`, forced RLS)
  and `society_unit.block_id`, and replaces the per-society label key with
  `UNIQUE NULLS NOT DISTINCT (tenant_id, block_id, unit_label)`. It adds `unit_label_history`,
  `unit_meter`, and the unit columns `unit_type`, `super_builtup_area_sqft`, `bedrooms`,
  `intercom_extension` and `billing_address`. Each distinct wing typed on an existing unit becomes a
  `WING` block that its units point at; the backfill runs as the table owner with forced RLS lifted
  for the migration's transaction only.
- **Endpoints (Secretary):** `GET`/`POST /api/v1/blocks`, `GET /api/v1/blocks/{id}/units`,
  `GET /api/v1/units/{id}/label-history`, `GET`/`POST /api/v1/units/{id}/meters`. `PUT /api/v1/units/{id}`
  takes `blockId` and the billing attributes, and records the earlier (block, label) when either changes.
- Unit lists sort by block `sortOrder`, then label.

## Acceptance criteria

| Criterion | Test |
|---|---|
| Two blocks can each hold a unit labelled 101; a villa society with no blocks still works | `UnitAdministrationIT.twoBlocksCanEachHoldUnit101AndASocietyWithoutBlocksStillWorks` (a second block-less 101 is refused) |
| `GET`/`POST /api/v1/blocks` and `GET /api/v1/blocks/{id}/units` work and are tenant-isolated | Same test: another society's Secretary sees no blocks and gets `404` on the block's units |
| A renamed unit keeps its earlier label in `unit_label_history` | `aRenamedUnitKeepsItsEarlierLabelAndStoresBillingAttributesAndMeters` |
| The billing attributes and `unit_meter` are stored, and docs name which SOC-101 formula reads each | Same test; the table in `docs/api/units.md` |
| A block has a kind and a `sort_order` used in lists | The blocks test checks list order by `sortOrder` |

`BlockMigrationIT` checks the wing backfill under a non-superuser, non-`BYPASSRLS` deployer.

## Notes

- `wing` stays as free text for display; `blockId` is the identity.
- `PUT /units/{id}` replaces the unit, so a client that leaves out the new fields clears them.
