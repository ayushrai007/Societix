# SOC-53 — Per-society settings registry

## Delivery

The typed registry, current and historical reads, and tenant-scoped GET/PUT API are implemented.
The existing SOC-40 audit chain records each settings change in the same transaction. Each
`society_setting` row represents an immutable revision. Registry defaults are version 0, and a
per-society, per-key transaction lock coordinates updates even before the first revision exists.
Database triggers enforce contiguous revision numbers and audit every insert, including a direct SQL
write. The API rechecks the member's write role after obtaining the setting lock and holds the
membership row through the change.

See [society settings](../api/society-settings.md) for the initial registry and API.

## Verification

- JDK 25, Maven wrapper: `./mvnw -B verify` passed (204 unit/slice tests and 264 integration tests, zero failures or errors).
- The generated ERD was refreshed using `SOCIETIX_ERD_WRITE=true` with `ErdDiagramIT`.
  The full verification on master `7664655` passed with normal read-only ERD checking.
- RLS, tenant-qualified foreign keys, concurrent version checks, idempotent retries, direct SQL audit enforcement, and authorization rechecks were verified using real PostgreSQL in Testcontainers. The accounting-period error-response regression test also passes with the module handler taking precedence over the shared validation handler.
- Status: implementation verified against current master, awaiting the reserved migration stack and re-review.

## Acceptance criteria

| Acceptance criterion | Evidence |
|---|---|
| GET and PUT work, and tenant A cannot read or write tenant B settings | `SocietySettingsIT.defaultsAreVisibleWithVersionZeroAndDoNotCreateAuditRows`, `societySettingsAreIsolatedForReadsAndWritesAndFailClosedWithoutTenant` |
| Values outside the schema or range return 400 | `SettingKeyTest.refusesWrongTypesRangesAndUnknownKeys`, `SocietySettingsIT.validationAndPerKeyRolesAreEnforced` |
| Every actual change increments the version and writes an audit entry | `SocietySettingsIT.changesAreVersionedAuditedAndIdempotentAndHistoricalVersionsRemainReadable` |
| Retry and concurrent update safety | Same test and `concurrentChangesFromTheSameVersionCanCommitOnlyOneRevision` |
| SOC-42 resource metadata is included when its schema is available | `SocietySettingsIT.settingsRevisionNamesItsResourceWhenAuditMetadataIsAvailable` |
| Missing or malformed identity claims return 403 | `SocietySettingsIT.settingsEndpointsRejectMissingOrMalformedIdentityClaims` |
| Direct SQL cannot skip a revision or omit the audit entry | `SocietySettingsIT.databaseEnforcesContiguousVersionsAndAuditsEveryRevision` |
| Role changes while a settings update is waiting are enforced | `SocietySettingsIT.authorizationIsRecheckedWhenTheSettingLockBecomesAvailable` |
| Malformed request bodies return the validation problem code | `SocietySettingsIT.malformedRequestBodiesUseTheStandardValidationError` |
| Optional setting values can be cleared and older versions remain readable | `SocietySettingsIT.optionalSettingsCanBeSetAndClearedWithoutChangingEarlierVersions` |

## Decisions and follow-ups

- Billing is monthly and vacant units are exempt by default. The invoice day, due day and start
  date have registry entries. The initial invoice/day defaults are 1 and 10; SOC-101 owns plan
  activation, end-of-month handling and tax settings.
- SOC-101 uses the Secretary's new-unit billing choice (next regular cycle or prorated current
  cycle) and the explicitly designated primary owner. These are unit-level changes in the planned
  unit-administration follow-up, and are separate from this registry.
- The approved paid-credit policy is recorded in [the billing contract](../api/billing.md) and
  the SOC-101/107 prompts. Include it in both implementing PR descriptions.
- Before SOC-101 consumes the note approval threshold, agree how changes to that policy are independently authorized.
- Gate retention remains owned by the merged gate policy, and notification quiet hours remain owned by SOC-33. The registry does not duplicate those domain settings. SOC-240 defines per-amenity booking policies.

## Before merging SOC-53

- [ ] Wait for the [reserved migrations](../database-migrations.md#order-of-the-reserved-versions)
      through V35 (V33 is unused). Keep V36 off shared databases until then.
- [x] Integrate master after #50. Keep its single `StaleVersionException` and global handlers with
      `ProblemCode` and `traceId`. In `SettingKey` and `SocietySettingController`, pass `null` for the
      optional `BadRequestException` suffix so the shared handler emits `SOC-400-VALIDATION` once.
      Preserve the accounting advice at order 0 for period close and ledger adjustments as well
      as period and request controllers.
- [x] After V26, supply the required `display_name` in the `SocietySettingsIT` membership fixture.
- [ ] Once #61 supplies V32, write `society_setting` and the revision ID unconditionally in
      `audit_society_setting()`. Remove the pre-V32 fallback and the test's temporary audit columns.
      Verify the resource and actor against the migrated audit log.
- [x] Run `./mvnw verify` in `backend/` after integrating SOC-50.
- [ ] Repeat full verification after the remaining migrations through V35 land.
