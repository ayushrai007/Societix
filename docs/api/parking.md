# Parking API

SOC-127 records parking areas, their slots, and which unit holds each slot for which dates.
Parking disputes turn on history, so nothing is deleted: areas and slots are retired and allotments
are released. Review item: PRK-02.

## Rules

- **The committee manages parking.** `SECRETARY`, `TREASURER` and `COMMITTEE_MEMBER` write; they and
  the `AUDITOR` read.
- **A slot has one holder on any day.** PostgreSQL refuses two allotments of one slot whose dates
  overlap, whatever the application does.
- **Dates are whole days.** An allotment runs from `validFrom` up to, not including, `validUntil`.
  Without `validUntil` it is open-ended. All dates use the society’s time zone.
- **Only resident slots are allotted.** Slots in a `VISITOR` area are not allotted to units.
- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)). Another society's record answers `404`.

## Data

```mermaid
erDiagram
    parking_area ||--o{ parking_slot : "has"
    parking_slot ||--o{ parking_allotment : "is allotted by"
    society_unit ||--o{ parking_allotment : "holds"
    vehicle |o--o{ parking_allotment : "parks in"
    parking_area {
        uuid id
        text name
        text kind "RESIDENT or VISITOR"
        boolean covered
        boolean active
    }
    parking_slot {
        uuid id
        uuid area_id
        text label "unique in its area"
        text vehicle_kind
        text status "ACTIVE or RETIRED"
    }
    parking_allotment {
        uuid id
        uuid slot_id
        uuid unit_id
        uuid vehicle_id "optional"
        daterange valid_during
        boolean cancelled
        timestamptz released_at
    }
```

The generated diagram with every column is in [the gate ERD](../diagrams/erd/gate.md). Vehicles are
described in [the vehicle register](vehicles.md).

## Allotment states

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: POST /parking-allotments
    ACTIVE --> RELEASED: POST /parking-allotments/{id}/release
    RELEASED --> [*]
```

An allotment whose `validUntil` has passed without a release stays `ACTIVE` in status but is no
longer in force: it does not block retiring the slot and is left out of the default list.

## Endpoints

Errors use `application/problem+json`.

| Method | Path | Result |
|---|---|---|
| `GET` | `/api/v1/parking-areas` | `{items, nextCursor: null}` for every area with its count of active slots |
| `GET` | `/api/v1/parking-areas/{areaId}` | The area and its slots |
| `POST` | `/api/v1/parking-areas` | `201` and the area |
| `POST` | `/api/v1/parking-areas/{areaId}/slots:bulk` | `200` with `created`, `existing` and the slots |
| `POST` | `/api/v1/parking-areas/{areaId}/retire` | The retired area. `409` while an allotment is in force |
| `POST` | `/api/v1/parking-slots/{slotId}/retire` | The retired slot. `409` while an allotment is in force |
| `GET` | `/api/v1/parking-allotments?unitId&slotId&active&limit&cursor` | `{items, nextCursor}` ordered by start date then id, both descending. `active` defaults to `true` |
| `GET` | `/api/v1/parking-allotments/{allotmentId}` | One allotment |
| `POST` | `/api/v1/parking-allotments` | `201` and the allotment |
| `POST` | `/api/v1/parking-allotments/{allotmentId}/release` | The released allotment |

### Create an area

```json
{ "name": "Basement 1", "kind": "RESIDENT", "covered": true }
```

Names are unique in a society. Repeating the same request returns the area that exists; the same
name with a different kind or cover answers `409 SOC-409-CONFLICT`.

### Create slots in bulk

```json
{ "prefix": "B1-", "from": 8, "to": 12, "vehicleKind": "FOUR_WHEELER" }
```

- Creates `B1-08` to `B1-12`. Numbers are padded to the width of `to`, so labels sort in order.
- A label that already exists in the area is left as it is and counted in `existing`, so a repeated
  or overlapping range is safe.
- A range holds at most 500 numbers. `vehicleKind` uses the vehicle kinds.
- A retired area takes no new slots (`409`).

### Allot a slot

```json
{ "slotId": "…", "unitId": "…", "vehicleId": null, "validFrom": "2027-01-01", "validUntil": null }
```

- `validFrom` defaults to today.
- `vehicleId`, when given, must be an active vehicle of that unit whose kind matches the slot
  (`400` otherwise).
- Repeating the same request returns the allotment that exists.
- Any other overlap on the slot answers `409 SOC-409-CONFLICT`. So does a retired slot or area, and
  a slot in a visitor area.

### Release an allotment

Release frees the slot from today in the society’s time zone. Earlier occupied days remain
protected against overlap. A release on or before the first day cancels the entire period.
The API returns `RELEASED` with `validUntil` equal to `validFrom` in that case. The database keeps
the planned range for history and excludes cancelled rows from the overlap check. Releasing
an expired allotment preserves its original end. A retry returns the first release.

### Page through allotments

Use `active=false` to include history. The default `limit` is 50 and the maximum is 100. Pass
`nextCursor` as `cursor` with the same filters until it is null. An invalid cursor or limit returns
`400`. The ID breaks ties between allotments starting on the same day.

### Retire a slot or an area

Refused with `409` while an allotment is in force, including one that starts in the future.
Retiring an area also retires its slots. Retirement cannot be undone; create a new slot or area.

## Not built yet

- Parking charges. They are a charge basis in billing (SOC-101, PRK-03).
- Visitor parking sessions (PRK-04, parked).
- A resident's view of their own slot.
- Slots that hold more than one vehicle. `capacity` is fixed at 1.
