# SOC-43 — Readiness probe and configuration contract

Merge state: **Open**, not merged. Owner: Shree. Built by Aditya on 2026-12-20 so it does not wait.

## What was built

- **Probes:** `/actuator/health/liveness` and `/actuator/health/readiness` are on and public. Details
  are shown only to platform administrators.
- **Readiness group:** readiness state, database, Redis, and four new indicators in
  `platform.health` and `platform.notification.internal`:

| Indicator | `DOWN` when | Other states |
|---|---|---|
| `migrations` | A migration in the build is pending or failed | Details: current version, pending, failed |
| `firebaseAdmin` | Firebase Admin is not running and `societix.health.firebase-admin-required` is `true` (default) | `UP` with "not configured" when not required |
| `notificationProviders` | never | `UNAVAILABLE` when a channel is a fail-closed stub; details per channel (`in-app`, `whatsapp`, `sms`) |
| `outboxLag` | never | `DEGRADED` when the oldest due, unparked event is older than `societix.health.outbox-lag-threshold` (default 5 minutes) |

- **Two new statuses**, `UNAVAILABLE` and `DEGRADED`, answer `200`. In the readiness group they sort
  before `UP`, so the readiness status shows them. For the overall health they sort after `UP`, so
  `/health` and `/actuator/health` stay `UP` while an SMS provider is missing.
- **Metrics flag:** `SOCIETIX_METRICS_ENABLED` (`societix.security.metrics-enabled`, default `false`)
  opens `/actuator/metrics` to platform administrators. It no longer depends on
  `SOCIETIX_SOCIETY_CREATION_ENABLED`.
- **`docs/standards/configuration.md`** lists every setting with its default and effect.

## Acceptance criteria

| Criterion | Test |
|---|---|
| Readiness reports `DOWN` when migrations, Redis or Firebase Admin are not ready, and reports provider `UNAVAILABLE` states | `FirebaseAdminReadinessIT.readinessIsDownWithoutFirebaseAdmin` (`503`, liveness still `200`); `HealthIndicatorsTest.aPendingMigrationIsDown` and `firebaseAdminIsDownOnlyWhenRequiredAndMissing`; `ReadinessIT.readinessShowsUnavailableProvidersButStaysInTraffic` (WhatsApp and SMS `UNAVAILABLE`, readiness `200`); `ReadinessIT.anOldDueOutboxEventMakesReadinessDegradedNotDown`. Redis uses Spring Boot's own indicator, included in the group and checked `UP` in `ReadinessIT`. |
| Metrics access has its own flag, independent of society creation | `MetricsEnabledTest` (metrics on, creation off: metrics allowed, creation `403`) and `MetricsDisabledTest` (creation on, metrics off: metrics `403`) |
| `docs/standards/configuration.md` lists every flag with default and effect | The page; its rule asks each PR that changes a setting to update it |

`ReadinessIT.livenessAndTheOverallHealthIgnoreProviderStates` checks that liveness, `/actuator/health`
and `/health` stay `UP` while providers are `UNAVAILABLE`.

## Notes

- Tests run without Firebase Admin, so `src/test/resources/application-test.yml` sets
  `societix.health.firebase-admin-required: false`; `FirebaseAdminReadinessIT` sets it back to `true`.
- `.env.example` sets it to `false` for local runs, which usually have no Firebase Admin.
- No migration. SOC-23 (#52) changes the `SOCIETIX_JOBS_ZONE` default to `Asia/Kolkata`; whichever of
  the two merges second updates the row in `configuration.md`.
