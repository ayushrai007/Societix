# Amenities API

Amenities are what a society lets its members book: the clubhouse, courts, guest rooms. This page
covers the set-up built in SOC-240: amenities, their units, weekly slots, closures and booking
rules. Bookings (SOC-241) and fees and deposits (SOC-242) are planned and are not on this page yet.

General rules (errors, paging, `Idempotency-Key`, versions) are in [conventions](conventions.md).

## Terms

| Term | Meaning |
|---|---|
| Amenity | Something bookable, such as "Tennis court". Its `kind` is fixed when it is created |
| `EXCLUSIVE` | One booking takes the whole slot (of one unit, where the amenity has units) |
| `SHARED_CAPACITY` | Several bookings share a slot, up to the slot's `capacity` (a gym, a pool) |
| Unit | A bookable part of an amenity, such as "Court 1" and "Court 2". Not a flat |
| Slot template | A slot that repeats every week: a weekday, a start time and a length |
| Policy | The booking rules of an amenity. Each change is a new version |
| Closure | A period in which the amenity cannot be used |

## Times and money

- A slot's `localStart` is a time of day in the society's time zone (`society.timezone`), sent as
  `HH:mm` and returned as `HH:mm:ss`. `weekday` is `MONDAY` to `SUNDAY`.
- A closure's `from` and `to`, and a slot's `startsAt` and `endsAt` in availability, are instants in
  UTC, such as `2027-03-01T00:30:00Z`.
- Money is in minor units (paise), as whole numbers.

## Who can do what

| Action | Roles |
|---|---|
| Read amenities, policies, closures and availability | Secretary, Treasurer, Committee member, Facility manager, Auditor, Owner, Tenant |
| Create or change amenities, units, slot templates and closures | Secretary, Treasurer, Committee member, Facility manager |
| Add a policy version | Secretary, Treasurer, Committee member |

Only the committee sets the rules because they carry fees and the restriction on members in arrears.

## Endpoints

Every `POST` that creates something needs an `Idempotency-Key` header.

| Method and path | What it does |
|---|---|
| `GET /api/v1/amenities` | Lists amenities by name. `active=true|false`, `cursor` and `limit` are optional |
| `GET /api/v1/amenities/{id}` | One amenity with `units`, `slotTemplates` and `currentPolicy` |
| `POST /api/v1/amenities` | Creates an amenity: `name`, `kind`, optional `location`. `201` |
| `PATCH /api/v1/amenities/{id}` | Changes `name`, `location` or `active`. Needs `expectedVersion` or `If-Match` |
| `POST /api/v1/amenities/{id}/units` | Adds a unit: `label`. `201` |
| `POST /api/v1/amenities/{id}/units/{unitId}/deactivate` | Takes a unit out of use. `204` |
| `POST /api/v1/amenities/{id}/slot-templates` | Adds a weekly slot: `weekday`, `localStart`, `durationMinutes`, `capacity`. `201` |
| `POST /api/v1/amenities/{id}/slot-templates/{slotTemplateId}/deactivate` | Takes a weekly slot out of use. `204` |
| `GET /api/v1/amenities/{id}/policies` | Every policy version, newest first |
| `GET /api/v1/amenities/{id}/policies/{version}` | One policy version |
| `POST /api/v1/amenities/{id}/policies` | Adds the next policy version. `201` |
| `GET /api/v1/amenities/{id}/closures` | Closures that have not ended and are not cancelled |
| `POST /api/v1/amenities/{id}/closures` | Adds a closure: `from`, `to`, `reason`. `201` |
| `POST /api/v1/amenities/{id}/closures/{closureId}/cancel` | Cancels a closure |
| `GET /api/v1/amenities/{id}/availability?date=2027-03-01` | The open slots of one day |

Nothing is deleted. An amenity, a unit and a slot template are switched off; a closure is
cancelled. Deactivating or cancelling twice changes nothing.

The `Location` header of a new unit or slot template is the amenity, which lists them. For a
closure it is the closure list, and for a policy it is that version.

### Rules for slots

- `durationMinutes` is 15 to 1440 and the slot must end on the day it starts.
- Two active slots of one amenity must not overlap on the same weekday (`409`).
- A slot of an `EXCLUSIVE` amenity has `capacity` 1. For two courts, add two units.

## Policy

A policy has ten rules:

| Field | Meaning |
|---|---|
| `advanceDays` | How many days ahead a slot can be booked (0 to 365) |
| `maxPerUnitPerPeriod` | Bookings one flat may hold in a calendar month. Leave out for no limit |
| `approvalRequired` | Whether the committee approves each booking |
| `feeMinor` | Fee per booking |
| `depositMinor` | Refundable deposit per booking |
| `guestAllowed` | Whether guests may come |
| `guestFeeMinor` | Fee per guest. Must be 0 when guests are not allowed |
| `cooldownMinutes` | The gap a flat must leave between two of its bookings |
| `rulesText` | House rules shown to the member, up to 4000 characters |
| `restrictionBylawReference` | The bylaw that allows refusing a member in arrears. Leave out and nobody is refused for arrears |

`POST .../policies` adds version 1, then 2, and so on. The version before it ends at the moment
the new one starts, so exactly one version applies at any time. A version is never edited or
deleted; the database refuses it. A booking (SOC-241) will store the id of the version it was made
under, so later changes to the rules do not change that booking.

Send `expectedCurrentVersion` (0 when there is no version yet) to be refused with `409
SOC-409-STALE-VERSION` if someone else added a version first.

The response carries the ten rules with `id`, `version`, `validFrom` and `validTo` (`null` for the
current version).

Societix only records these rules in SOC-240. They are applied to bookings in SOC-241.

## Availability

```http
GET /api/v1/amenities/{id}/availability?date=2027-03-01
```

```json
{
  "date": "2027-03-01",
  "timezone": "Asia/Kolkata",
  "slots": [
    {
      "slotTemplateId": "…",
      "localStart": "06:00:00",
      "startsAt": "2027-03-01T00:30:00Z",
      "endsAt": "2027-03-01T01:30:00Z",
      "capacity": 1,
      "unitIds": ["…"]
    }
  ],
  "closures": [
    { "id": "…", "from": "2027-03-01T10:00:00Z", "to": "2027-03-01T14:00:00Z", "reason": "Floor repairs", "cancelledAt": null }
  ]
}
```

- `date` is a day in the society's time zone.
- A slot is omitted if its start falls in a clock gap, or if the clock changes before the slot ends.
  A slot may end exactly at the change. When a start time occurs twice, only its first occurrence
  can be offered. Offered slots keep their full duration and do not overlap.
- A slot that a closure touches at all is left out. `closures` lists the closures that touch the day.
- `unitIds` lists the amenity's active units; it is empty for an amenity without units.
- An amenity that is switched off has no slots.
- Bookings do not exist yet, so nothing else takes a slot away. SOC-241 will remove booked slots.

## Errors

| Status | Code | When |
|---|---|---|
| 400 | `SOC-400-VALIDATION` | A field is missing or out of range, a slot crosses midnight, `to` is not after `from` |
| 403 | `SOC-403-…` | The caller's role may not do this |
| 404 | `SOC-404-…` | The amenity, unit, slot, policy version or closure is not in this society |
| 409 | `SOC-409-…` | The name or label is already used, or the slot overlaps another |
| 409 | `SOC-409-STALE-VERSION` | The amenity or its policy changed since the caller read it |
| 409 | `SOC-409-IDEMPOTENCY-CONFLICT` | The same `Idempotency-Key` was used with a different request |
