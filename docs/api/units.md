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

Returns a page of current and ended stays, ordered by start time. Each item contains
`membershipId`, `relationship` (`OWNER_RESIDENT`, `TENANT`, `FAMILY` or `CARETAKER`), `movedInOn` and
nullable `movedOutOn` (society-local calendar dates), and `startedAt` and nullable `endedAt` (when
the stay was recorded). Pagination uses the same defaults and bounds as unit listing. Since SOC-17 an
owner who lived in the unit shows as `OWNER_RESIDENT`, not `OWNER`.

## Owners, residents and household members (SOC-17)

Owning a unit, living in it and being a member are separate. A member may own several units, a unit
may have co-owners, and a member may live in or look after more than one unit.

- `GET /api/v1/units/{unitId}/owners` returns `{"items":[{"membershipId","shareBasisPoints","startsOn","endsOn","origin","verified"}],"nextCursor":null,"version":7}`:
  every ownership that has not ended, in effect from `startsOn` until the day before `endsOn` (`null`
  when no end is scheduled). That is today's owners and any allocation scheduled to start later.
  Shares are basis points; co-owners' known shares in effect on any day add up to at most 10000.
  `origin` is `RECORDED` for ownership the Secretary or an approval recorded, and `LEGACY_RESIDENCE`
  for ownership inferred from an owner's stay before SOC-17, whose dates are not verified (see below).
  `verified` is `true` for recorded ownership and for inferred ownership the Secretary has confirmed.
- `POST /api/v1/units/{unitId}/owners/{membershipId}/confirmation` (no body) is the Secretary confirming
  the member's inferred ownership of the unit after checking it: its dates and share stay as they are and
  it becomes `verified`. Confirming again changes nothing; a member with no ownership of the unit that has
  not ended gets `404`. Wrong shares are corrected with `PUT /owners/shares`, whose new rows are recorded.
  `shareBasisPoints` is `null` when the share is unknown (see below); billing and voting must not
  assume a split for such a unit.
- `GET /api/v1/units/{unitId}/residents` returns `{"items":[{"membershipId","relationship","movedInOn"}],"nextCursor":null}`:
  who lives in or looks after the unit now.
- `POST /api/v1/units/{unitId}/owners` with `{"membershipId","shareBasisPoints","startsOn"}` records an
  approved resident member as an owner. `startsOn` defaults to today. A share that would take the
  total above 10000, a member who already owns the unit, or a unit where a current owner's share is
  unknown, returns `409`.
- `PUT /api/v1/units/{unitId}/owners/shares` with
  `{"effectiveFrom":"2026-12-21","expectedVersion":7,"shares":[{"membershipId","shareBasisPoints"}]}` is
  the Secretary's explicit allocation. `expectedVersion` is the `version` from `GET /owners` (also returned
  by `POST /owners` and this call); a changed allocation sent with an older version returns
  `409 SOC-409-STALE-VERSION` and changes nothing. It names every current owner once (otherwise `409`), each share is 1 to 10000
  and together they add up to at most 10000 (otherwise `400`). The current rows end on `effectiveFrom`
  and new rows start that day, so earlier shares, known or unknown, stay as history. Sending the shares
  already in force (a retry) changes nothing and adds no history. `effectiveFrom` may be in the future;
  until then the earlier shares stay in force: `GET /owners` lists them with `endsOn` set to that day,
  next to the scheduled shares, and those owners keep their membership if they move out meanwhile.
- An ownership change (`PUT /owners/shares`, or `POST /owners`'s `startsOn`) cannot start before the
  unit's latest ownership row (`409`), so it never slips under an allocation recorded or scheduled for
  a later day. The database also refuses any row that would take the known shares in effect on any day
  above 10000. It checks one change per unit at a time, so two transactions that each fit cannot
  together take the unit above 10000: the second waits for the first and is then refused.
- `POST /api/v1/units/{unitId}/household-members` with `{"membershipId","relationship","movedInOn","roles"}`
  adds a member as `FAMILY` or `CARETAKER`. `movedInOn` defaults to today and cannot be in the future
  (`400`), because a scheduled move-in is not supported yet; a vacant unit becomes active.
  - An approved resident member joins the household; `roles` must be left out (`400`).
  - A pending resident membership is onboarded here: its membership request must have asked for this
    unit and relationship (otherwise `409`, and it stays pending). The Secretary approves it with
    `roles` (required, `400` without), as on `POST /membership-requests/{id}/approve`, and the stay
    starts on `movedInOn`.

A person who is not a member yet requests membership with `"relationship":"FAMILY"` or `"CARETAKER"`
and an existing `unitId`: that is a pending `FAMILY` (or `CARETAKER`) membership. The Secretary
onboards it with `POST /household-members` above, or approves it like any other request. A proposed
unit is refused for these relationships.

Approving an `OWNER` application records ownership as well as residence, and never changes the
existing owners' shares. On a unit with no current owner the new owner holds 10000. On a unit that
already has owners, the new owner's share is unknown until the Secretary records the allocation with
`PUT /owners/shares`.

### Ownership history from before SOC-17

V27 turned each owner's stay into an ownership row with the stay's dates (`origin` `LEGACY_RESIDENCE`;
the stay's end may not be when the ownership ended, for instance when an owner moved out and kept the
unit). `GET /owners` returns that `origin` with `verified` `false`, so clients can show such an ownership
as inferred until the Secretary confirms it or records new shares. Until then it gives the owner dues,
payment and tickets, as before SOC-17, but no vote (unit access rules, SOC-19). The old
records hold no shares:

- An owner whose stay overlapped no other owner's stay of the unit held it alone: `10000`.
- Where owners' stays overlapped, the split is unknown and the share is `null`, so no past or present
  date adds up to more than the whole. The Secretary records current shares with `PUT /owners/shares`.

All these endpoints are Secretary-only and return `404` for a unit or member of another society.

## Change unit lifecycle

`PUT /api/v1/units/{unitId}/lifecycle`

```json
{"lifecycleState":"VACANT","expectedVersion":3}
```

`lifecycleState` and `expectedVersion` are required and must be `ACTIVE`, `INACTIVE`, or `VACANT`. An occupied unit cannot
be changed to `ACTIVE` or `INACTIVE`. Moving an occupied unit to `VACANT` ends its active stays
(residence only). Owners keep their ownership and membership. An occupant who no longer lives in or looks
after any unit of the society today, in the society's calendar, and has no ownership that has not
ended (a scheduled ownership that starts later counts), is suspended. Changes to one
member's units run one at a time, so vacating two of their units at once still suspends them. On
suspension their authorization version increments and a membership-claims synchronization event is
queued in the same transaction. A society must retain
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

- **No transfer or end of ownership yet.** Ownership rows end only when the Secretary records new
  shares. Dated transfers are SOC-61 (RES-06). Past unknown shares cannot be corrected yet; only the
  current allocation can be recorded.
- **Move dates use Asia/Kolkata.** Today's date for `startsOn` and `movedInOn` defaults is taken in
  Asia/Kolkata until SOC-23's per-society calendar merges.
- **`wing` remains as text.** Blocks are the identity since SOC-18; the free-text `wing` field is
  kept for display and may be dropped once clients use `blockId`. The gate directory already shows
  the block's name in its place.
- **Offset paging.** Lists use `page`/`size` with a cap of 100. This is allowed for capped admin
  lists, but larger or append-only lists move to cursor paging (see
  [API conventions](conventions.md), SOC-50).
