# Vehicle register API

SOC-126 records the vehicles of each unit and the access tags issued for them. Plate and tag
readers (SOC-124) and the import (SOC-201) match against this register. Review item: PRK-01.

## Rules

- **A vehicle belongs to one unit.** The committee and eligible residents manage it.
  The unit endpoints and `/me/vehicles` both check `UnitAccessPolicy` for `MANAGE_VEHICLES`. An approved resident must have
  an `OWNER_RESIDENT`, `TENANT` or `FAMILY` stay from the move-in date up to, but excluding, the
  move-out date in the society’s time zone. A caretaker or a non-resident owner has no access through that
  relationship. Committee permissions and read-only auditor access are separate.
- **One active registration number per society.** Numbers are compared after normalising: upper
  case, letters and digits only. `mh 12 ab-1234` and `MH12AB1234` are the same vehicle.
- **Retire, never delete.** A retired vehicle keeps its history and frees its number, so a sold car
  can be registered by its new owner.
- **Registration numbers are personal data.** Guards see only the last four characters. Numbers and
  tag references are never logged.
- **Tags are stored as hashes.** The tag reference itself is never stored.
- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)). Another society's unit or vehicle answers `404`.

## Endpoints

Errors use `application/problem+json`.

| Method | Path | Who | Result |
|---|---|---|---|
| `GET` | `/api/v1/units/{unitId}/vehicles?includeRetired` | Eligible resident of the unit, committee, Auditor | `{items, nextCursor: null}`: active vehicles, or all with `includeRetired=true` |
| `GET` | `/api/v1/units/{unitId}/vehicles/{vehicleId}` | Same | One vehicle, including a retired one |
| `POST` | `/api/v1/units/{unitId}/vehicles` | Eligible resident of the unit, committee | `201` and the vehicle |
| `DELETE` | `/api/v1/units/{unitId}/vehicles/{vehicleId}` | Eligible resident of the unit, committee | `204`. Retires the vehicle and returns its tags |
| `GET` | `/api/v1/me/vehicles` | Any resident or committee member | `{items, nextCursor: null}`: active vehicles of the units the caller lives in |
| `PUT` | `/api/v1/units/{unitId}/vehicles/{vehicleId}/tags/{tagId}` | Committee | The vehicle with the tag issued |
| `POST` | `/api/v1/units/{unitId}/vehicles/{vehicleId}/tags/{tagId}/return` | Committee | The vehicle with the tag returned |
| `GET` | `/api/v1/gate/vehicles?registration=` or `?unitId=` | Guard | `{items, nextCursor: null}` with masked numbers |

"Committee" is `SECRETARY`, `TREASURER` or `COMMITTEE_MEMBER`. A resident who does not live in the
unit gets `404`, the same as for a unit that does not exist.

Every vehicle response includes `wing` alongside `unitLabel`. As in the gate directory, this is the
block name or the legacy wing when the unit has no block.

### Add a vehicle

```json
{ "registrationNumber": "MH 12 AB 1234", "kind": "FOUR_WHEELER", "makeModel": "Tata Nexon", "ownerMembershipId": null }
```

- Only the committee may supply a non-null `ownerMembershipId`. A resident doing so receives `403`.
- `kind` is `TWO_WHEELER`, `FOUR_WHEELER`, `EV_FOUR_WHEELER` or `OTHER`. Parking slots (SOC-127) and
  the per-slot parking charge (SOC-101) use the same values.
- `registrationNumber` must normalise to 4 to 12 letters and digits, or the answer is
  `400 SOC-400-VALIDATION`.
- Adding a number that is already active on the same unit returns that vehicle, so a retry is safe.
- A number active on another unit answers `409 SOC-409-CONFLICT`.

### Tags

`PUT .../tags/{tagId}` with a tag id the client chooses:

```json
{ "kind": "FASTAG", "reference": "34161FA820328EE8", "issuedOn": "2026-12-01" }
```

- `kind` is `RFID`, `FASTAG` or `STICKER`. `issuedOn` defaults to today in the society’s time zone.
- Repeating the request with the same id changes nothing. The same id with a different tag, or a
  tag that is in use on another vehicle, answers `409`.
- A returned tag can be issued again. Retirement and issuance lock the same vehicle row.
  Retirement returns all outstanding tags. Issuing a tag after retirement returns `409`.
- The stored hash is SHA-256 of the society id, the kind and the reference, so the same tag in two
  societies gives unrelated hashes.

### What a guard sees

`GET /api/v1/gate/vehicles` takes exactly one of `registration` (an exact number, any spacing) or
`unitId`. Each item carries the vehicle id, unit id, label and wing, kind, and the number with all but
its last four characters hidden: `••••••1234`. Owner, model and tags are left out.

Visitor vehicle numbers are not collected at the gate, so there is no visitor list to mask and
nothing for the 30-day rule to delete. A ticket that starts collecting them must add both.

## Matching and importing from another module

`com.societix.gate.vehicles.VehicleRegister` (named interface `vehicles` of the gate module):

| Method | Use |
|---|---|
| `findActive(tenantId, registrationNumber)` | A plate reader matches a number |
| `findByTag(tenantId, kind, tagReference)` | A tag reader matches a tag in use |
| `register(tenantId, newVehicle, registeredByMembershipId)` | The import adds a vehicle; repeating it returns the same vehicle |
| `normalise(registrationNumber)`, `mask(normalised)` | The comparison and display rules above |

## Not built yet

- Plate and tag reading at the gate (SOC-124) and the vehicle import (SOC-201).
- Changing a vehicle's details. Retire it and add it again.
- An owner check: `ownerMembershipId` must be a member of the society, not necessarily of the unit.
