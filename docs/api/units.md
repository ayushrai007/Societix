# Unit administration API

All endpoints require a valid Firebase bearer token with the `SECRETARY` role for the society in
the token's `tenantId` claim. Unit identifiers are scoped to that society; a unit from another
society is returned as not found.

## List units

`GET /api/v1/units?page=0&size=50`

Returns a page of units: units without a block first, then each block in its `sortOrder`, and units
by label within each. `page` defaults to `0` and must be non-negative. `size` defaults to `50` and
must be between `1` and `100`.

```json
{
  "items": [
    {
      "unitId": "uuid",
      "blockId": "uuid or null",
      "blockName": "Tower A",
      "unitLabel": "101",
      "wing": "A",
      "floorLabel": "1",
      "carpetAreaSqft": 925.50,
      "lifecycleState": "ACTIVE",
      "version": 3,
      "unitType": "APARTMENT",
      "superBuiltupAreaSqft": 1250.50,
      "bedrooms": 3,
      "intercomExtension": "1101",
      "billingAddress": "Flat 101, Tower A, Lake Road, Pune"
    }
  ],
  "page": 0,
  "size": 50,
  "totalElements": 1
}
```

## Update unit details

`PUT /api/v1/units/{unitId}`

Replaces the unit's editable details; a field left out is cleared. `unitLabel` is required (1–80
characters); `wing` is optional (up to 80 characters), `floorLabel` is optional (up to 40
characters), and `carpetAreaSqft` is optional, positive, and supports up to 8 integer digits and 2
decimal places. Since SOC-18 a unit's identity is its block and label: two blocks may each hold a
"101", and in a society without blocks (`blockId` null) labels stay unique. `blockId` must be a block
of the society (`404` otherwise). Changing the label or block keeps the earlier pair in the unit's
label history.

Billing attributes (all optional) and the SOC-101 charge rules that read them:

| Field | Values | Read by |
|---|---|---|
| `unitType` | `APARTMENT`, `VILLA`, `ROW_HOUSE`, `SHOP`, `OFFICE`, `PLOT` | Rules priced by unit type, for example a higher rate for shops |
| `superBuiltupAreaSqft` | positive, 8.2 digits | Rules on super built-up area (rate per sq ft) |
| `carpetAreaSqft` | positive, 8.2 digits | Rules on carpet area (rate per sq ft) |
| `bedrooms` | 0 to 20 | Rules by flat size, for example a per-BHK water charge |
| `intercomExtension` | letters, digits and `-`, up to 16 | Not a charge basis; printed on the bill and used by the gate |
| `billingAddress` | up to 500 characters | Not a charge basis; printed on the bill instead of the unit label |
| meters (below) | `ELECTRICITY`, `WATER`, `GAS` with a number | Metered rules (reading times rate) |

```json
{
  "unitLabel": "A-101",
  "wing": "A",
  "floorLabel": "1",
  "carpetAreaSqft": 925.50,
  "expectedVersion": 3
}
```

Returns the updated unit using the same shape as a list item. `expectedVersion` is the unit's
`version` from a read and is required; an older value returns `409 SOC-409-STALE-VERSION` and
changes nothing (SOC-50). Every change, including an approval that activates the unit, raises
`version`.

## Blocks, label history and meters (SOC-18)

- `GET /api/v1/blocks` returns `{"items":[{"blockId","name","kind","sortOrder"}],"nextCursor":null}`.
- `POST /api/v1/blocks` with `{"name":"Tower A","kind":"TOWER","sortOrder":1}` creates a block and
  returns `201` with `Location: /api/v1/blocks/{blockId}/units`. `kind` is `TOWER`, `WING`, `BLOCK` or
  `PHASE`; `sortOrder` defaults to 0. A name already used in the society returns `409`.
- `GET /api/v1/blocks/{blockId}/units` lists the block's units; a block of another society is `404`.
- `GET /api/v1/units/{unitId}/label-history` returns the unit's earlier
  `{"blockId","unitLabel","validUntil"}` pairs, newest first, so issued bills keep their label.
- `GET /api/v1/units/{unitId}/meters` and `POST` with `{"meterKind":"WATER","meterNumber":"W-88231"}`
  list and add the unit's meters. A meter number is unique per kind in the society (`409`).

V28 turned each wing typed on an existing unit into a `WING` block and linked its units, and gave a
pending application whose proposed wing named one of those blocks that block. It does the
applications one society at a time with `app.tenant_id` set, because forced RLS on
`unit_application` hides them from the deployer otherwise.

A proposed unit is placed in a block only by `proposedUnit.blockId`, which must be one of the society's
blocks (`400` otherwise). Its `wing` is a free-text note and is never matched to a block: in a society
that has blocks, a proposed unit with a `wing` and no `blockId` is refused with `400`, so a mistyped
name cannot create a unit outside every block. With neither, the unit has no block, as a villa would.
An older pending application that names a wing but no block is not approved into a new unit (`409`);
the secretary creates the unit in its block and approves with that `unitId`.

## Read occupancy history

`GET /api/v1/units/{unitId}/occupancy-history?page=0&size=50`

Returns a page of current and ended occupancy records, ordered by start time. Each item contains
`membershipId`, `relationship` (`OWNER` or `TENANT`), `startedAt`, and nullable `endedAt`.
Pagination uses the same defaults and bounds as unit listing.

## Change unit lifecycle

`PUT /api/v1/units/{unitId}/lifecycle`

```json
{"lifecycleState":"VACANT","expectedVersion":3}
```

`lifecycleState` and `expectedVersion` are required and must be `ACTIVE`, `INACTIVE`, or `VACANT`. An occupied unit cannot
be changed to `ACTIVE` or `INACTIVE`. Moving an occupied unit to `VACANT` ends its active
occupancies, suspends its approved occupant memberships, increments their authorization versions,
and queues membership-claims synchronization events in the same transaction. A society must retain
at least one approved Secretary; an attempt to vacate the only Secretary's unit is rejected and
rolled back.

## Errors

Errors use `application/problem+json` and include a Societix `code`. Common outcomes are:

- `400 SOC-400-VALIDATION` — invalid pagination or request fields.
- `401` — missing or invalid bearer token.
- `403` — caller does not have the Secretary role.
- `404 SOC-404-NOT-FOUND` — unit is not in the caller's society.
- `409 SOC-409-CONFLICT` — duplicate label or invalid lifecycle transition.

## Known limits (planned follow-ups)

The behaviour above is what is built and is unchanged. These limits are known and planned to
change. The reasons are in `docs/reviews/nobrokerhood-comparison-changes.md`.

- **One active occupancy per membership.** A membership can be linked to only one unit at a
  time, so an owner of two flats in the same society cannot be linked to both. Planned (SOC-17,
  RES-03).
- **Only `OWNER` and `TENANT`.** There is no family member, co-owner share, or "owner not
  residing" relationship. Planned (SOC-17, RES-03).
- **Vacating suspends owners too.** Moving a unit to `VACANT` suspends every approved occupant
  membership, including owners who let out the flat or leave it empty. They lose society access
  while they still owe maintenance and hold a vote. Planned (SOC-17, RES-03): vacating ends
  residence only; ownership and membership stay.
- **`wing` remains as text.** Blocks are the identity since SOC-18; the free-text `wing` field is
  kept for display and may be dropped once clients use `blockId`. The gate directory already shows
  the block's name in its place.
- **Offset paging.** Lists use `page`/`size` with a cap of 100. This is allowed for capped admin
  lists, but larger or append-only lists move to cursor paging (see
  [API conventions](conventions.md), SOC-50).
