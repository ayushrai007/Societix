# SOC-53 — Per-society settings registry

## Delivery

The typed registry, current and historical reads, and tenant-scoped GET/PUT API are implemented.
The existing SOC-40 audit chain records each settings change in the same transaction. Each
`society_setting` row represents an immutable revision. Registry defaults are version 0, and a
per-society, per-key transaction lock coordinates updates even before the first revision exists.

See [society settings](../api/society-settings.md) for the initial registry and API.

## Verification

- JDK 25, Maven wrapper: `./mvnw -B verify` passed (122 unit/slice tests and 171 integration tests, zero failures or errors).
- The generated ERD was refreshed using `SOCIETIX_ERD_WRITE=true` with `ErdDiagramIT`.
- RLS, tenant-qualified foreign keys, concurrent version checks, idempotent retries and the audit chain were verified using real PostgreSQL in Testcontainers.
- Status: implementation complete on the feature branch, awaiting PR review and merge.

## Acceptance criteria

| Acceptance criterion | Evidence |
|---|---|
| GET and PUT work, and tenant A cannot read or write tenant B settings | `SocietySettingsIT.defaultsAreVisibleWithVersionZeroAndDoNotCreateAuditRows`, `societySettingsAreIsolatedForReadsAndWritesAndFailClosedWithoutTenant` |
| Values outside the schema or range return 400 | `SettingKeyTest.refusesWrongTypesRangesAndUnknownKeys`, `SocietySettingsIT.validationAndPerKeyRolesAreEnforced` |
| Every actual change increments the version and writes an audit entry | `SocietySettingsIT.changesAreVersionedAuditedAndIdempotentAndHistoricalVersionsRemainReadable` |
| Retry and concurrent update safety | Same test and `concurrentChangesFromTheSameVersionCanCommitOnlyOneRevision` |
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
- SOC-33 and SOC-141 integrate their operational settings with this registry. SOC-240 defines
  per-amenity booking policies.
- V36 is reserved above the open migration numbers. Check the merge order before applying it,
  and preserve the new audit action when integrating pending audit migrations.
