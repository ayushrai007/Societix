# SOC-19 — Unit-scoped object authorization

Merge state: **Open**, not merged. Owner: Shree. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-17 (#55), which it needs for dated ownership and residence. No migration.

## What was built

- `platform.authorization.UnitAccessPolicy` resolves (membership, unit, purpose) from the member's
  own ownership and residence rows on a date, with the purpose x relationship matrix in
  [`docs/api/authorization.md`](../api/authorization.md). `require(...)` throws `404` for a unit the
  member may not use for the purpose.
- `GET /api/v1/me/units` and `GET /api/v1/me/units/{unitId}` show the caller's own units, through the
  policy.
- `UnitScopeFixture`, a reusable test society with an owner, a non-resident co-owner, a tenant, an
  ex-tenant, an unrelated resident and a guard.

## Acceptance criteria

| Criterion | Test |
|---|---|
| `UnitAccessPolicy` answers `VIEW_DUES`, `PAY`, `APPROVE_VISITOR`, `RAISE_TICKET`, `BOOK` and `VOTE` from dated ownership and residence | `UnitScopeIT.eachRelationshipGetsItsPurposes` (including the ex-tenant before, on and after the move-out date) |
| Ownership inferred from old residence records gives no vote until the Secretary confirms it | `ownershipInferredFromOldRecordsGivesNoVoteUntilTheSecretaryConfirmsIt` (dues, payment and tickets only, `UNVERIFIED_OWNER`; the vote from the confirmation's date, not before it) |
| Owner access starts and ends on the ownership's dates | `ownershipAccessStartsAndEndsOnItsEffectiveDates` (a hand-over: the outgoing owner has every owner purpose the day before and none on the date; the incoming owner the reverse) |
| A unit the caller cannot see returns `404`, not `403` | `aUnitTheMemberCannotUseIsNotFoundNotForbidden`, `meUnitsShowsOnlyTheCallersOwnUnits`, `anotherSocietysUnitIsNotFound` |
| A reusable `UnitScopeIT` fixture covers owner, tenant, ex-tenant after end date, co-owner, unrelated resident and guard | `UnitScopeFixture` |
| `docs/api/authorization.md` documents the purpose x relationship matrix | The page |

## Notes

- No `/me/units/{unitId}/...` endpoint existed on master to retrofit. The dues, visitor and ticket
  endpoints that come with SOC-101, SOC-120 and SOC-221 call `UnitAccessPolicy.require` first.
- SOC-23 (#52) is a sibling stack on #50, so its `BusinessCalendar` is not here yet. Whichever merges
  second switches the policy's dates to it and adds the time-zone boundary test (#57 review, 2026-12-23).
- Two matrix choices are inferred and listed on the authorization page for the committee to confirm.
