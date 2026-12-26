# Authorization: roles and unit scope

Two checks decide whether a request may act.

1. **Role and society.** The signed token's society and roles, checked against current membership
   state on every request (see [request society context](request-tenancy.md)). `@PreAuthorize`
   decides which roles may call an endpoint, for example only a `SECRETARY` manages units.
2. **Unit scope (SOC-19, PLT-02).** For anything about one unit, such as its dues or its visitors,
   `platform.authorization.UnitAccessPolicy` decides from the member's own **dated** ownership and
   residence rows on that day. A role alone never grants access to a unit: an `OWNER` of B-1204 may see
   its dues and not B-1205's.

A unit the member may not use for the purpose is reported as **`404 SOC-404-NOT-FOUND`**, never `403`,
so a member cannot learn which units exist.

## Purpose x relationship matrix

A member's relationships to a unit on a date come from `unit_ownership` (`starts_on <= day <
ends_on`) and `unit_occupancy` (`moved_in_on <= day < moved_out_on`). The membership must be an
approved resident membership. A purpose is allowed when any of the member's relationships allows it.

| Purpose | `OWNER` | `UNVERIFIED_OWNER` | `OWNER_RESIDENT` | `TENANT` | `FAMILY` | `CARETAKER` |
|---|---|---|---|---|---|---|
| `VIEW_DUES` | yes | yes | | | | |
| `PAY` | yes | yes | | | | |
| `APPROVE_VISITOR` | | | yes | yes | yes | yes |
| `RAISE_TICKET` | yes | yes | yes | yes | yes | |
| `BOOK` | | | yes | yes | yes | |
| `MANAGE_VEHICLES` | | | yes | yes | yes | |
| `VOTE` | yes | | | | | |

`OWNER` and `UNVERIFIED_OWNER` come from `unit_ownership`. Ownership is `UNVERIFIED_OWNER` when SOC-17's
V27 inferred it from an owner's stay before SOC-17 (`origin` `LEGACY_RESIDENCE`) and the Secretary has
not confirmed it yet (`POST /units/{unitId}/owners/{membershipId}/confirmation`, see
[units](units.md)). It keeps what owners had before SOC-17, dues, payment and tickets, but gives no vote,
because its dates and shares were never checked. Recorded ownership is `OWNER`; confirmed ownership is
`OWNER` from the society date of the confirmation onward. A confirmation does not reach back, so a check
for an earlier date, such as a frozen voter roll's record date (SOC-161, SOC-162), still sees
`UNVERIFIED_OWNER`.
Ownership counts on `[starts_on, ends_on)`: a scheduled change gives the outgoing owner every owner
purpose until the day before and none from the date, and the incoming owner none until the date.

Dates are the society's own. When no date is given (`access(tenant, membership, unit)`, `require`,
`GET /api/v1/me/units`), "today" is `UnitAccessPolicy.today(tenant)`, the current instant's date in the
society's `timezone` through SOC-23's `BusinessCalendar`, never Asia/Kolkata or the server's zone. The
date of a confirmation is taken in the same zone. So at 20:00 UTC on 31 August a hand-over on 1 September
has already happened for a Pune society (01:30 on the 1st) but not for a London one (21:00 on the 31st).
An explicit date (`access(..., on)`, `allows(..., on)`, `units(..., on)`) is used as given.

So an owner who lives in the flat may do everything; a co-owner who lives elsewhere may see dues,
pay, vote and raise tickets but not approve visitors or book; a tenant may approve visitors, raise
tickets and book but never sees the owner's dues or votes. Someone who has moved out, a resident of
another flat and a security guard have no unit purposes. Inferred choices (the review's RES-03 and
PLT-02 reasoning) to confirm with the committee: tenants do not pay through the app until SOC-101 bills
them directly, and caretakers only approve visitors.

## Endpoints

- `GET /api/v1/me/units` lists the caller's units today:
  `{"items":[{"unitId","unitLabel","relationships":["OWNER","OWNER_RESIDENT"],"purposes":[...]}],"nextCursor":null}`.
- `GET /api/v1/me/units/{unitId}` returns one of them, or `404` when the caller has no relationship to it.

Every later `/api/v1/me/units/{unitId}/...` endpoint (dues, payments, visitors, tickets, bookings,
votes) calls `UnitAccessPolicy.require(tenant, membership, unit, purpose)` first. Tests reuse
`UnitScopeFixture`, which builds an owner, a non-resident co-owner, a tenant, an ex-tenant, an
unrelated resident and a guard around one unit.

## Not covered yet

- Committee roles (`SECRETARY`, `TREASURER`) act on all units through their own endpoints; they are not
  part of this matrix.
