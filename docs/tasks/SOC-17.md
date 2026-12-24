# SOC-17 — Separate unit ownership, residence and membership

Merge state: **Open**, not merged. Owner: Shree. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-50 (#50); migration V27.

## What was built

- **V27** adds `unit_ownership` (dated, `share_basis_points` 1 to 10000, a constraint trigger that
  keeps a unit's active shares at or below 10000, forced RLS). It widens `unit_occupancy` to
  `OWNER_RESIDENT`, `TENANT`, `FAMILY`, `CARETAKER`, adds `moved_in_on` and `moved_out_on` (DATE),
  and keys active stays by (tenant, unit, member). Each owner's stay, current or past, becomes an
  ownership row with the same dates (`origin` `LEGACY_RESIDENCE`). A stay that overlapped no other
  owner's is `10000`; overlapping stays get an unknown (`NULL`) share instead of a guessed split.
  Family members and caretakers may apply only to an existing unit.
- The backfill runs as the table owner with forced RLS lifted for the migration's transaction only,
  so it works under a non-superuser, non-`BYPASSRLS` deployer.
- **Approval:** an `OWNER` application records ownership and `OWNER_RESIDENT` residence. It never
  changes existing shares: the first owner holds `10000`, a later co-owner's share is unknown until
  the Secretary records the allocation with `PUT /units/{id}/owners/shares`.
- **Household members:** `POST /household-members` onboards a pending `FAMILY` or `CARETAKER`
  membership whose request matches the unit and relationship, approving it with the given roles.
- **Vacating** ends residence only. A member is suspended only when they no longer live in, look
  after or own any unit. An ownership scheduled to start later still counts, so a buyer who moves out
  of their old flat first keeps their membership.
- **Endpoints:** `GET /api/v1/units/{id}/owners`, `GET /api/v1/units/{id}/residents`,
  `POST /api/v1/units/{id}/owners`, `PUT /api/v1/units/{id}/owners/shares`,
  `POST /api/v1/units/{id}/household-members`.

## Acceptance criteria

| Criterion | Test |
|---|---|
| An owner can hold two units; co-owners' active shares sum to at most 10000 | `UnitAdministrationIT.anOwnerCanHoldTwoUnitsAndCoOwnersShareAtMostTheWhole` (approving a co-owner leaves 6000 and an unknown share; the Secretary records 6000/4000, then 5000/3000/2000 for a third owner; wrong owner sets, totals, duplicates and dates are refused) |
| Vacating ends residence only; ownership and membership remain; a tenant is suspended only when no other active relationship exists | `vacatingEndsResidenceButOwnersKeepOwnershipAndMembership`, `aTenantWhoStillLivesElsewhereIsNotSuspended`, `aScheduledOwnerWhoMovesOutBeforeTheOwnershipStartsKeepsTheirMembership` |
| Owners, residents and household-members endpoints work (including a pending `FAMILY` membership) and are tenant-isolated | `householdMembersJoinAnExistingUnitAndOwnershipEndpointsAreTenantIsolated` (a pending `FAMILY` member is onboarded with roles and a move-in date; a mismatched relationship leaves it pending; another society's Secretary gets `404` on all three) |
| Inferred ownership is told apart from recorded ownership and can be confirmed | `ownershipInferredFromOldResidenceRecordsIsMarkedAsSuch` (`GET /owners` returns `origin` `LEGACY_RESIDENCE` and `verified` `false`; the Secretary's confirmation keeps its dates and share and makes it verified; a non-owner gets `404`); `UnitResidenceMigrationIT` (every back-filled row, including the moved-out owner's, is `LEGACY_RESIDENCE`) |
| Two concurrent writes cannot allocate more than the whole | `twoTransactionsCannotTogetherAllocateMoreThanTheWholeUnit` (two transactions add 6000 each; the second waits for the first and is refused with `23514`) |
| A scheduled ownership change leaves today's owners in effect until its date | `aScheduledShareChangeLeavesTodaysOwnersInEffectUntilItsDate` (`GET /owners` lists today's 60/40 with `endsOn`, beside the scheduled 50/50; an owner who moves out meanwhile stays approved) |
| Move dates are calendar dates and existing occupancy rows are migrated without loss | `UnitResidenceMigrationIT` (eight stays kept, seven ownership rows, overlapping owners unknown, sole owners 10000, no day above 10000, Kolkata dates, run as a non-superuser) |
| `docs/api/units.md` and `docs/tasks/SOC-14.md` describe the new model | Both updated |

## Decisions

- **Household members.** A pending `FAMILY` or `CARETAKER` membership is a normal membership request
  with that relationship and an existing `unitId`, because a membership needs the person's own
  signed-in identity. `POST /household-members` onboards it (approval with roles plus the stay), or
  adds an already approved member to the household.
- **Shares are never guessed.** Old records hold no shares, so overlapping legacy owners get an
  unknown share, and approving a co-owner never re-splits existing shares. Only the Secretary's
  explicit `PUT /owners/shares` sets them (agreed in the #55 review, 2026-12-21).
- **Today's date** for defaults and the backfill is taken in Asia/Kolkata. SOC-23 (#52) adds the
  per-society calendar; whichever merges second switches these to `BusinessCalendar`.
- The occupancy history's `relationship` now says `OWNER_RESIDENT` where it said `OWNER`. Clients
  reading it change with this PR; there are none in production.

## Notes for other PRs

- Tests that insert `unit_occupancy` with `'OWNER'` must use `'OWNER_RESIDENT'`.
- SOC-19 (unit-scoped authorization) builds on these tables.
