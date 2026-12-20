# SOC-17 — Separate unit ownership, residence and membership

Merge state: **Open**, not merged. Owner: Shree. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-50 (#50); migration V27.

## What was built

- **V27** adds `unit_ownership` (dated, `share_basis_points` 1 to 10000, a constraint trigger that
  keeps a unit's active shares at or below 10000, forced RLS). It widens `unit_occupancy` to
  `OWNER_RESIDENT`, `TENANT`, `FAMILY`, `CARETAKER`, adds `moved_in_on` and `moved_out_on` (DATE),
  and keys active stays by (tenant, unit, member). Each owner's stay, current or past, becomes an
  ownership row with the same dates; co-owners living there now share equally. Family members and
  caretakers may apply only to an existing unit.
- The backfill runs as the table owner with forced RLS lifted for the migration's transaction only,
  so it works under a non-superuser, non-`BYPASSRLS` deployer.
- **Approval:** an `OWNER` application records ownership and `OWNER_RESIDENT` residence; the owner
  takes the unowned share, or, on a fully owned unit, the shares are split equally from today with
  the earlier rows kept as history.
- **Vacating** ends residence only. A member is suspended only when they no longer live in, look
  after or own any unit.
- **Endpoints:** `GET /api/v1/units/{id}/owners`, `GET /api/v1/units/{id}/residents`,
  `POST /api/v1/units/{id}/owners`, `POST /api/v1/units/{id}/household-members`.

## Acceptance criteria

| Criterion | Test |
|---|---|
| An owner can hold two units; co-owners' active shares sum to at most 10000 | `UnitAdministrationIT.anOwnerCanHoldTwoUnitsAndCoOwnersShareAtMostTheWhole` (6000 plus the remaining 4000; another share is refused; a third owner splits 3334/3333/3333) |
| Vacating ends residence only; ownership and membership remain; a tenant is suspended only when no other active relationship exists | `vacatingEndsResidenceButOwnersKeepOwnershipAndMembership`, `aTenantWhoStillLivesElsewhereIsNotSuspended` |
| Owners, residents and household-members endpoints work and are tenant-isolated | `householdMembersJoinAnExistingUnitAndOwnershipEndpointsAreTenantIsolated` (another society's Secretary gets `404` on all three) |
| Move dates are calendar dates and existing occupancy rows are migrated without loss | `UnitResidenceMigrationIT` (four stays kept, three ownership rows, Kolkata dates, run as a non-superuser) |
| `docs/api/units.md` and `docs/tasks/SOC-14.md` describe the new model | Both updated |

## Decisions

- **Household members.** A pending `FAMILY` or `CARETAKER` membership is a normal membership request
  with that relationship and an existing `unitId`, because a membership needs the person's own
  signed-in identity. `POST /household-members` is the Secretary's way to add an already approved
  member to a unit's household.
- **Today's date** for defaults and the backfill is taken in Asia/Kolkata. SOC-23 (#52) adds the
  per-society calendar; whichever merges second switches these to `BusinessCalendar`.
- The occupancy history's `relationship` now says `OWNER_RESIDENT` where it said `OWNER`. Clients
  reading it change with this PR; there are none in production.

## Notes for other PRs

- Tests that insert `unit_occupancy` with `'OWNER'` must use `'OWNER_RESIDENT'`.
- SOC-19 (unit-scoped authorization) builds on these tables.
