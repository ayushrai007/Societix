# Unit administration API

All endpoints require a valid Firebase bearer token with the `SECRETARY` role for the society in
the token's `tenantId` claim. Unit identifiers are scoped to that society; a unit from another
society is returned as not found.

## List units

`GET /api/v1/units?page=0&size=50`

Returns a page of units ordered by label. `page` defaults to `0` and must be non-negative. `size`
defaults to `50` and must be between `1` and `100`.

```json
{
  "items": [
    {
      "unitId": "uuid",
      "unitLabel": "A-101",
      "wing": "A",
      "floorLabel": "1",
      "carpetAreaSqft": 925.50,
      "lifecycleState": "ACTIVE",
      "version": 3
    }
  ],
  "page": 0,
  "size": 50,
  "totalElements": 1
}
```

## Update unit details

`PUT /api/v1/units/{unitId}`

Replaces the unit's editable details. `unitLabel` is required (1–80 characters); `wing` is
optional (up to 80 characters), `floorLabel` is optional (up to 40 characters), and
`carpetAreaSqft` is optional, positive, and supports up to 8 integer digits and 2 decimal places.
Unit labels must be unique within the society.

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

- `GET /api/v1/units/{unitId}/owners` returns `{"items":[{"membershipId","shareBasisPoints","startsOn"}],"nextCursor":null}`:
  the current owners. Shares are basis points; co-owners' active shares add up to at most 10000.
- `GET /api/v1/units/{unitId}/residents` returns `{"items":[{"membershipId","relationship","movedInOn"}],"nextCursor":null}`:
  who lives in or looks after the unit now.
- `POST /api/v1/units/{unitId}/owners` with `{"membershipId","shareBasisPoints","startsOn"}` records an
  approved resident member as an owner. `startsOn` defaults to today. A share that would take the
  total above 10000, or a member who already owns the unit, returns `409`.
- `POST /api/v1/units/{unitId}/household-members` with `{"membershipId","relationship","movedInOn"}`
  adds an approved resident member as `FAMILY` or `CARETAKER`. `movedInOn` defaults to today; a vacant
  unit becomes active.

A person who is not a member yet joins a household by requesting membership with
`"relationship":"FAMILY"` or `"CARETAKER"` and an existing `unitId`: that is a pending `FAMILY` (or
`CARETAKER`) membership, which the Secretary approves like any other. A proposed unit is refused for
these relationships.

Approving an `OWNER` application records ownership as well as residence. The new owner takes the
unowned share of the unit. If the owners already hold all of it (a co-owner applying for the same
flat), the shares are split equally from today; the earlier shares end today and stay as history.

All four endpoints are Secretary-only and return `404` for a unit or member of another society.

## Change unit lifecycle

`PUT /api/v1/units/{unitId}/lifecycle`

```json
{"lifecycleState":"VACANT","expectedVersion":3}
```

`lifecycleState` and `expectedVersion` are required and must be `ACTIVE`, `INACTIVE`, or `VACANT`. An occupied unit cannot
be changed to `ACTIVE` or `INACTIVE`. Moving an occupied unit to `VACANT` ends its active stays
(residence only). Owners keep their ownership and membership. An occupant who no longer lives in, looks
after or owns any unit of the society is suspended: their authorization version increments and a
membership-claims synchronization event is queued in the same transaction. A society must retain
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

- **No transfer or end of ownership yet.** Ownership ends only by a co-owner split. Dated transfers
  are SOC-61 (RES-06).
- **Move dates use Asia/Kolkata.** Today's date for `startsOn` and `movedInOn` defaults is taken in
  Asia/Kolkata until SOC-23's per-society calendar merges.
- **Unit label is the identity.** Labels are unique per society and `wing` is free text, so two
  towers that both have a flat "101" must use labels such as "A-101" and "B-101", and nothing stops
  "A-101" being recorded in wing "B". Planned (SOC-18, RES-08): blocks or wings as records, part of
  the unit's uniqueness, with label history.
- **Offset paging.** Lists use `page`/`size` with a cap of 100. This is allowed for capped admin
  lists, but larger or append-only lists move to cursor paging (see
  [API conventions](conventions.md), SOC-50).
