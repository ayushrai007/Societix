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
- **Unit label is the identity.** Labels are unique per society and `wing` is free text, so two
  towers that both have a flat "101" must use labels such as "A-101" and "B-101", and nothing stops
  "A-101" being recorded in wing "B". Planned (SOC-18, RES-08): blocks or wings as records, part of
  the unit's uniqueness, with label history.
- **Offset paging.** Lists use `page`/`size` with a cap of 100. This is allowed for capped admin
  lists, but larger or append-only lists move to cursor paging (see
  [API conventions](conventions.md), SOC-50).
