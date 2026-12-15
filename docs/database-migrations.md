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
├── V16__create_units_and_occupancy.sql # SOC-14 tenant-scoped unit and occupancy records
├── V17__create_accounting_period_lifecycle.sql # SOC-100 part 2 period modes, generation, posting rule, journal sealing
└── V22__guard_accounting_period_close.sql # SOC-100 part 2B close, reopen and year-close guards
```

V13 is intentionally unused because V14 and V15 are already in the migration history. Flyway
rejects applying an older migration after a higher version has been applied: the default validation
stops startup with `Detected resolved migration not applied to database`. Do not enable
[`outOfOrder`](https://documentation.red-gate.com/fd/flyway-out-of-order-setting-277579015.html) to get
around it. If a higher version merges first, renumber the unmerged migration to the next free version.

Recent and reserved versions (keep migrations in this order; take the next free number if a
reservation lapses):

| Version | Task | Contents |
|---|---|---|
| V12 | SOC-106 (PR #25) | `V12__create_vendor_payouts.sql`: vendor payouts and payout ledger accounts |
| V14 | SOC-31 ([#29](https://github.com/ayushrai007/Societix/pull/29)) | `V14__create_notification_delivery_attempts.sql`: tenant-scoped delivery attempt status and timestamps |
| V15 | SOC-40 ([#30](https://github.com/ayushrai007/Societix/pull/30)) | Audit log and chain |
| V16 | SOC-14 | `V16__create_units_and_occupancy.sql`: tenant-scoped unit applications, unit master, and occupancy history |
| V17 | SOC-100 part 2 | `V17__create_accounting_period_lifecycle.sql`: period modes, generation and backfill, lifecycle, posting trigger and journal sealing ([plan](delivery/tasks/SOC-100-accounting-periods.md)) |
| V18 | SOC-120/121/122 | Planned gate operations; finalize migration contents in the relevant implementation PR |
| V19 | SOC-160 ([#38](https://github.com/ayushrai007/Societix/pull/38), open) | Meeting notices and channel preferences |
| V20 | SOC-164 ([#39](https://github.com/ayushrai007/Societix/pull/39), open) | Committee handover |
| V21 | SOC-180 | Proposed; no pull request yet |
| V22 | SOC-100 part 2B | `V22__guard_accounting_period_close.sql`: database guards for closing, reopening and the financial-year close, and the idempotency key of a close step |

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
- No personal data in migrations (no seed rows with real names, phones, or emails).

## Running the backend against a local database

The backend uses three database roles on `jdbc:postgresql://localhost:5432/societix`:

| Role (default name) | Used by | Settings |
|---|---|---|
| `societix` (owner) | Flyway, to run migrations; owns the schema and tables | `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD` |
| `societix_app` (runtime) | The application's own queries | `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` |
| `societix_outbox_queue_reader` | Owns narrowly scoped `SECURITY DEFINER` functions for RLS-bypassing maintenance | Provisioned by Flyway's `beforeMigrate.sql` callback; `NOLOGIN`, `NOSUPERUSER`, `BYPASSRLS`; permanently `SELECT` on `outbox` and on `society(id)` only |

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

V17 (SOC-100 part 2) uses the queue reader in two ways:

- **Permanent: `SELECT (id)` on `society`.** The daily accounting-period job must know which societies
  exist. `accounting_period_tenants(after, limit)` returns society IDs only, and only the runtime role
  may call it. The job then handles each society in its own transaction under that `app.tenant_id`. Do
  not `REVOKE SELECT ON society` from the queue reader in a later migration, as V11 does after its
  backfill: a table-level revoke also removes this column grant, and the job would fail. If a
  migration needs a wider temporary grant, grant the column again afterwards.
- **Temporary: the backfill.** `SELECT` and `INSERT` on the period tables, `UPDATE` on
  `accounting_financial_year`, `INSERT` on `outbox` and `CREATE` on schema `public` are revoked in the
  same migration, and the helper is dropped. The migration role must own the schema or database.

V17 creates the `btree_gist` extension, which the no-overlap constraint needs. PostgreSQL marks it
[trusted](https://www.postgresql.org/docs/18/btree-gist.html), so a database owner without superuser
can install it.

V17 gives every society without periods the `MONTHLY` mode and the current financial year. A society
that already has periods becomes `MANUAL` and keeps its rows. If existing periods overlap or cross
31 March, V17 stops with a message and changes nothing; correct those rows, then start again.

V22 (SOC-100 part 2B) adds a nullable column, one partial unique index and two guard triggers. It adds no
table, grants no privilege, and rewrites no row. Like every migration, it must reach a database after the
lower versions: if V22 is applied first, Flyway refuses V18 to V21 afterwards. If it is ready to merge before
them, renumber whichever merges later.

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
