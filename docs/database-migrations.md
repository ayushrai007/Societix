# Database Migrations (Flyway)

**What this is:** how the backend's database schema is created and changed.
**Who should read it:** anyone adding or changing a table, column, index, or policy.

We never change the database by hand. Every schema change is a small SQL file in the backend,
and [Flyway](https://documentation.red-gate.com/fd/) applies those files, in order, every time the
application starts. That way every laptop, CI run, and server ends up with the identical schema.

## Where migrations live

```
backend/src/main/resources/db/migration/
├── V1__baseline.sql                    # empty baseline: the start of the schema history
├── V2__create_society.sql              # society tenant table and RLS policy
├── V3__grant_app_runtime_role.sql      # runtime-role privileges for society
├── V4__create_outbox.sql               # transactional outbox table
├── V5__configure_outbox_dispatch.sql   # outbox dispatch and queue-reader function
├── V6__park_exhausted_outbox_events.sql # park outbox events that exhaust retries
├── V9__create_identity_and_membership.sql # SOC-11 identity and membership
├── V10__create_resident_notifications.sql # SOC-30 in-app inbox and WhatsApp submission state
├── V11__create_ledger.sql              # SOC-100 chart of accounts, balanced ledger, fund seeds
├── V12__create_vendor_payouts.sql      # SOC-106 maker-checker vendor payouts and payout accounts
├── V14__create_notification_delivery_attempts.sql # SOC-31 channel attempts and delivery timestamps
├── V15__create_audit_log.sql           # SOC-40 tenant audit chains and triggers
└── V16__create_units_and_occupancy.sql # SOC-14 tenant-scoped unit and occupancy records
```

V7 and V8 are intentionally unused. Feature branches for SOC-11 (identity), SOC-30 (notifications)
and SOC-100 (ledger) used those numbers before they were renumbered to V9, V10 and V11 at merge, so
the numbers are not reused in case a branch build ever applied them.

V13 is intentionally unused because V14 and V15 are already in the migration history. Flyway
rejects applying an older migration after a higher version has been applied.

Recent and reserved versions (keep migrations in this order; take the next free number if a
reservation lapses):

| Version | Task | Contents |
|---|---|---|
| V12 | SOC-106 (PR #25) | `V12__create_vendor_payouts.sql`: vendor payouts and payout ledger accounts |
| V14 | SOC-31 ([#29](https://github.com/ayushrai007/Societix/pull/29)) | `V14__create_notification_delivery_attempts.sql`: tenant-scoped delivery attempt status and timestamps |
| V15 | SOC-40 ([#30](https://github.com/ayushrai007/Societix/pull/30)) | Audit log and chain |
| V16 | SOC-14 | `V16__create_units_and_occupancy.sql`: tenant-scoped unit applications, unit master, and occupancy history |
| V17 | SOC-100 part 2 | `V17__create_accounting_period_lifecycle.sql`: period modes, generation and backfill, lifecycle and posting trigger ([plan](delivery/tasks/SOC-100-accounting-periods.md)) |
| V18 | SOC-120/121/122 ([#32](https://github.com/ayushrai007/Societix/pull/32), open) | `V18__create_gate_operations.sql`: gate devices, gate operations addressed to a unit, and visit recipients |
| V19 | SOC-160 ([#38](https://github.com/ayushrai007/Societix/pull/38), open) | Meeting notices, notice recipients, notice policy and channel preferences |
| V20 | SOC-164 ([#39](https://github.com/ayushrai007/Societix/pull/39), open) | Committee terms and seats, handover packs, vendor contracts, bank signatories and tickets |

No version after V20 is reserved. The follow-up tickets added by the
[NoBrokerHood comparison review](reviews/nobrokerhood-comparison-changes.md) (for example SOC-15 to
SOC-19, SOC-23, SOC-111, SOC-112, SOC-126) take the next free number when their PR is opened, V21 or
later. Changes the review asks for in the open PRs #32, #38 and #39 stay inside V18, V19 and V20
while those migrations are unmerged; once a migration is merged, a change to its schema is always a
new migration.

Merge order for the open migration PRs: #38 (V19) first, then #39 (V20) rebased onto it with one
unified `GovernanceExceptionHandler`. #32 already uses V18; it must merge before any V19 or V20
migration reaches an environment, or it must be renumbered above the highest applied version.

When the backend starts, Flyway compares the files in that folder with the
`flyway_schema_history` table in the database and runs any file it has not run yet. Files that were
already applied are skipped, so starting the app again is safe.

## Naming convention

```
V<version>__<description>.sql
```

- `V` — capital V, for a *versioned* migration.
- `<version>` — the next whole number: `V2`, `V3`, `V4`, … Versions run in numeric order and must
  never repeat.
- `__` — **two** underscores separate the version from the description.
- `<description>` — lowercase words joined by single underscores, saying what the change does.

Examples: `V2__create_society_table.sql`, `V3__add_unit_number_index.sql`.

## How to add a new migration

1. Look in `backend/src/main/resources/db/migration/` and find the highest version number.
2. Create a new file with the next number, e.g. `V2__create_society_table.sql`.
3. Write plain PostgreSQL SQL in it. For any new tenant table, put the
   `ENABLE ROW LEVEL SECURITY` and `CREATE POLICY` statements in the **same** migration (see
   [codegen conventions](codegen/01-conventions.md)).
4. Run the backend tests from `backend/`:

   ```bash
   ./mvnw -B clean verify
   ```

   The tests start a real PostgreSQL 18 database in Docker (Testcontainers), so Docker must be
   running. `FlywayMigrationTest` fails if any migration does not apply cleanly.
5. Commit the migration together with the code that uses it.

## Rules

- **Never edit or rename a migration after it has been merged.** Flyway stores a checksum of every
  applied file and refuses to start if one changes. To fix a mistake, add a new migration.
- **Never delete a migration** that has been applied anywhere.
- One logical change per migration; keep them small.
- **Tenant-qualified foreign keys.** A foreign key from one tenant table to another tenant table must
  include `tenant_id` (for example `FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit (tenant_id, id)`,
  as V16 does). Row-level security stops cross-tenant reads, but a single-column key would let a bug link
  tenant A's row to tenant B's row without an error. Only the global tables (`identity_account`,
  `society`) may be referenced by `id` alone. An automated check is planned in SOC-44 (review item PLT-23).
- No personal data in migrations (no seed rows with real names, phones, or emails).

## Running the backend against a local database

The backend uses three database roles on `jdbc:postgresql://localhost:5432/societix`:

| Role (default name) | Used by | Settings |
|---|---|---|
| `societix` (owner) | Flyway, to run migrations; owns the schema and tables | `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD` |
| `societix_app` (runtime) | The application's own queries | `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` |
| `societix_outbox_queue_reader` | Owns narrowly scoped `SECURITY DEFINER` functions for RLS-bypassing maintenance | Provisioned by Flyway's `beforeMigrate.sql` callback; `NOLOGIN`, `NOSUPERUSER`, `BYPASSRLS`, normally `SELECT` on `outbox` only |

The runtime role is not a superuser, cannot bypass row-level security and owns no tables, so the
tenant RLS policies apply to every query the application makes; a query without a valid
`app.tenant_id` sees no tenant rows. Superusers and table owners bypass RLS, which is why the
application must never connect as the owner role.

Locally, `docker compose up` creates the owner as the image's `POSTGRES_USER`, and
`infra/postgres/initdb/10-create-app-runtime-role.sh` creates the runtime role. Flyway's
`beforeMigrate.sql` callback creates the queue reader when it is missing and grants membership to
the Flyway migration role before V5 runs. Because Flyway callbacks run on every migration startup,
this also covers existing data volumes where PostgreSQL init scripts do not rerun. If the queue
reader exists with unsafe attributes, startup fails closed. V5 grants it `SELECT` only on `outbox`
and uses it only for the function that returns pending tenant IDs. The application runtime role
remains `NOBYPASSRLS`.

SOC-100 temporarily grants the queue reader only the society and ledger privileges needed by a
security-definer fund backfill (including `CREATE` on schema `public`, so the migration role must own
the schema or database), then drops the helper and revokes those grants. It does not make the
application runtime or Flyway migration role a `BYPASSRLS` role.

Creating a `BYPASSRLS` role requires a PostgreSQL superuser; `CREATEROLE` alone is not enough.
The local Compose owner is the PostgreSQL bootstrap superuser. Production must run this callback
with a controlled Flyway identity that has superuser privileges for this provisioning step, while
the application runtime role remains unprivileged. The callback validates all queue-reader
attributes, tolerates concurrent creation by application instances, and avoids repeating a role
membership grant when the Flyway identity is already a member.

Rollout: deploy with the controlled Flyway provisioning privilege available so the callback can
create the role and V5 can transfer ownership of the queue function. Rollback: retain the role while
V5's function is owned by it; if the change must be reversed, first transfer the function back to
the migration owner and revoke the queue-reader's outbox/schema grants, then remove the role. Do not
remove it while the function still depends on it.

Init scripts run only on an empty data volume. Migrations grant the runtime role the table privileges it needs
(for example `V3__grant_app_runtime_role.sql`); a migration that adds a tenant table must grant
it too.

Real passwords are never committed; `.env.example` contains only throwaway local defaults. The
backend reads the repository-root `.env` when started from `backend/`; otherwise set the four
variables in your environment before starting the app:

```bash

cd backend
./mvnw spring-boot:run
```

To point at a different database, also set `SPRING_DATASOURCE_URL`.
