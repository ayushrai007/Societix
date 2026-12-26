# Database Migrations (Flyway)

**What this is:** how the backend's database schema is created and changed.
**Who should read it:** anyone adding or changing a table, column, index, or policy.

We never change the database by hand. Every schema change is a small SQL file in the backend,
and [Flyway](https://documentation.red-gate.com/fd/) applies those files, in order, every time the
application starts. That way every laptop, CI run, and server ends up with the identical schema.

## Where migrations live

The tree shows the files through V35. The table below lists later migrations and their reserved versions.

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
├── V18__create_gate_operations.sql    # Gate device, operation log and visit recipients
├── V19__create_meeting_notices_and_channel_preferences.sql # SOC-160 meeting notices, recipients, notice policy, resident channel preference
├── V20__create_committee_handover.sql  # SOC-164 contracts, signatories, committee terms, handover packs, tickets
├── V22__guard_accounting_period_close.sql # SOC-100 part 2B close, reopen and year-close guards
├── V23__create_vendor_master.sql      # SOC-112 vendor master, bank revisions, payouts by vendor_id
├── V24__add_versions_and_idempotency_records.sql # SOC-50 row versions and stored Idempotency-Key responses
├── V25__add_society_timezone_and_job_runs.sql # SOC-23 society time zone, holidays and job_run
├── V26__add_member_display_name_and_email.sql # SOC-16 member display name, encrypted email, name verification
├── V27__separate_unit_ownership_and_residence.sql # SOC-17 unit ownership, wider residence, move dates
├── V28__add_blocks_and_unit_attributes.sql # SOC-18 blocks, label history, unit attributes and meters
├── V29__allow_membership_in_several_societies.sql # SOC-15 membership in several societies and the selected society
├── V30__add_notification_read_state.sql # SOC-32 inbox read state and deep link
├── V31__add_notification_quiet_hours.sql # SOC-33 society quiet hours
├── V32__add_audit_log_filters.sql # SOC-42 audit-log filters by record, actor and time
├── V33__add_staff_membership_type.sql # SOC-51 STAFF membership type
├── V34__create_access_log.sql # SOC-144 access log and daily checkpoints
├── V35__create_member_consent.sql # SOC-142 consent choices
├── V41__add_committee_posts_and_delegations.sql # SOC-169 seat post titles and leave-cover delegations
├── V42__create_general_notices.sql   # SOC-166 general notices, frozen deliveries and read state
├── V43__create_ledger_vouchers.sql   # SOC-109 manual vouchers, number series, voucher fields on journals
├── V44__add_ledger_account_book.sql   # SOC-110 cash and bank book marks on ledger accounts, report indexes
├── V45__finish_payout_lifecycle.sql   # SOC-111 payout endings, reversals, provider inbox, reconciliation cases, hand-offs
├── V46__create_vendor_bills.sql       # SOC-113 vendor bills, payout allocations, account 2000 Vendors Payable
├── V47__create_polls.sql              # SOC-167 non-binding polls and their responses
├── V48__create_live_quorum.sql        # SOC-161 vote weighting, voter pools, frozen voter roll, attendance
├── V49__create_copilot_query_layer.sql # SOC-182 copilot views and the copilot query log
├── V50__create_knowledge_index.sql # SOC-180 pgvector knowledge index of help articles
├── V51__create_approval_chains.sql    # SOC-114 versioned approval policies, levels, rounds and decisions
├── V52__create_history_imports.sql   # SOC-200 part 2 import jobs, ledger mappings, read errors
├── V53__create_society_documents.sql # SOC-165 document folders, documents and versions
├── V54__create_asset_register.sql    # SOC-260 asset categories, assets, history and retirement
├── V55__create_workers.sql           # SOC-125 workers, unit assignments and passcode entries
├── V56__create_secret_e_voting.sql    # SOC-162 resolutions, who voted, the unlinkable ballot box, tallies, refused casts
├── V66__add_resolution_pass_rules.sql # SOC-162 follow-up: required pass rules, quorum, tally outcome
└── V68__add_resolution_fund_spending.sql # SOC-163 capex resolutions: fund lines frozen with ledger balances
```

V7 and V8 are intentionally unused. Feature branches for SOC-11 (identity), SOC-30 (notifications)
and SOC-100 (ledger) used those numbers before they were renumbered to V9, V10 and V11 at merge, so
the numbers are not reused in case a branch build ever applied them.

V13 is intentionally unused because V14 and V15 are already in the migration history. A gap in the
numbers is fine. A version that arrives late is not: see [the order rule](#order-of-the-reserved-versions).

Recent and reserved versions:

| Version | Task | Contents |
|---|---|---|
| V12 | SOC-106 (PR #25) | `V12__create_vendor_payouts.sql`: vendor payouts and payout ledger accounts |
| V14 | SOC-31 ([#29](https://github.com/ayushrai007/Societix/pull/29)) | `V14__create_notification_delivery_attempts.sql`: tenant-scoped delivery attempt status and timestamps |
| V15 | SOC-40 ([#30](https://github.com/ayushrai007/Societix/pull/30)) | Audit log and chain |
| V16 | SOC-14 | `V16__create_units_and_occupancy.sql`: tenant-scoped unit applications, unit master, and occupancy history |
| V17 | SOC-100 part 2A ([#43](https://github.com/ayushrai007/Societix/pull/43), merged) | `V17__create_accounting_period_lifecycle.sql`: period modes, generation and backfill, lifecycle, posting trigger and journal sealing ([plan](delivery/tasks/SOC-100-accounting-periods.md)) |
| V18 | SOC-120/121/122 ([#32](https://github.com/ayushrai007/Societix/pull/32), merged) | `V18__create_gate_operations.sql`: entry points, shifts, policy, visits, operations, and recipient snapshots |
| V19 | SOC-160 ([#38](https://github.com/ayushrai007/Societix/pull/38), merged) | `V19__create_meeting_notices_and_channel_preferences.sql`: meeting notices with proof of delivery, confirmed notice policy, and resident channel preferences |
| V20 | SOC-164 ([#39](https://github.com/ayushrai007/Societix/pull/39), merged) | `V20__create_committee_handover.sql`: vendor contracts, bank signatories, committee terms, handover packs, tickets; adds the two SOC-164 audit actions |
| V21 | — | Unused: SOC-180 took V50 instead |
| V22 | SOC-100 part 2B ([#44](https://github.com/ayushrai007/Societix/pull/44), merged) | `V22__guard_accounting_period_close.sql`: database guards for closing, reopening and the financial-year close, and the idempotency key of a close step |
| V23 | SOC-112 ([#48](https://github.com/ayushrai007/Societix/pull/48), merged) | `V23__create_vendor_master.sql`: vendor master, maker-checker bank revisions, `vendor_payout.vendor_id` with a back-fill from `vendor_reference`, bank snapshot at approval, approval revocation on a bank change |
| V24 | SOC-50 ([#50](https://github.com/ayushrai007/Societix/pull/50), merged) | `V24__add_versions_and_idempotency_records.sql`: `version` on payouts, bank revisions and units with a trigger that raises it on every update, and `idempotency_record` for Idempotency-Key replay |
| V25 | SOC-23 ([#80](https://github.com/ayushrai007/Societix/pull/80), merged) | `V25__add_society_timezone_and_job_runs.sql`: `society.timezone` with a known-zone trigger, `society_holiday`, and `job_run` with one row per (tenant, job kind, occurrence) |
| V26 | SOC-16 ([#54](https://github.com/ayushrai007/Societix/pull/54), merged) | `V26__add_member_display_name_and_email.sql`: `society_membership.display_name` (backfilled with a placeholder, then NOT NULL), `email_cipher`, and name-verification columns |
| V27 | SOC-17 ([#55](https://github.com/ayushrai007/Societix/pull/55)) | `V27__separate_unit_ownership_and_residence.sql`: `unit_ownership` with shares up to 10000 basis points, residence relationships `OWNER_RESIDENT`, `TENANT`, `FAMILY`, `CARETAKER`, move dates, one active stay per unit and member, and a backfill of ownership from owners' stays |
| V28 | SOC-18 ([#56](https://github.com/ayushrai007/Societix/pull/56)) | `V28__add_blocks_and_unit_attributes.sql`: `society_block`, unit identity (block, label) with `NULLS NOT DISTINCT`, `unit_label_history`, unit billing attributes, `unit_meter`, and blocks backfilled from typed wings |
| V29 | SOC-15 ([#58](https://github.com/ayushrai007/Societix/pull/58), merged) | `V29__allow_membership_in_several_societies.sql`: one active membership per society for an identity, `identity_account.selected_society_id` back-filled from existing approved or suspended memberships, and `identity_memberships(identity)` for listing a person's societies |
| V30 | SOC-32 ([#59](https://github.com/ayushrai007/Societix/pull/59)) | `V30__add_notification_read_state.sql`: `read_at` (the runtime role may update only this column, and a trigger keeps the first value), `resource_type` and `resource_id` as a deep link, and keyset indexes for the full and unread inbox |
| V31 | SOC-33 ([#60](https://github.com/ayushrai007/Societix/pull/60)) | `V31__add_notification_quiet_hours.sql`: `society.quiet_hours_start` and `quiet_hours_end` (default 22:00 to 07:00, read in the society time zone) |
| V32 | SOC-42 ([#61](https://github.com/ayushrai007/Societix/pull/61)) | `V32__add_audit_log_filters.sql`: `resource_type`, `resource_id` and `actor_membership_id` on `audit_log`, covered by a version 2 entry hash for new entries, with an index for each filter, producing triggers that name the record, an append trigger that records the acting membership, and a back-fill of existing entries |
| V33 | SOC-51 ([#62](https://github.com/ayushrai007/Societix/pull/62)) | `V33__add_staff_membership_type.sql`: `STAFF` membership type for outsourced accountants and facility managers. The roles themselves live in `society_membership.roles` with no database list |
| V34 | SOC-144 ([#63](https://github.com/ayushrai007/Societix/pull/63)) | `V34__create_access_log.sql`: append-only `access_log` and `access_log_checkpoint` under forced RLS, the day digest function, a narrow `SECURITY DEFINER` tenant list for the daily job, and the `ACCESS_LOG_CHECKPOINT` audit action |
| V35 | SOC-142 ([#64](https://github.com/ayushrai007/Societix/pull/64)) | `V35__create_member_consent.sql`: append-only `member_consent_event` under forced RLS, and a GIN index on membership roles for the member-list filter |
| V36 | SOC-53 ([#65](https://github.com/ayushrai007/Societix/pull/65), merged) | `V36__create_society_setting.sql`: versioned settings and audit action |
| V37 | SOC-52 ([#69](https://github.com/ayushrai007/Societix/pull/69)) | `V37__create_stored_file.sql`: private file metadata with forced tenant RLS, a forward-only lifecycle guard, and the society list the retention job reads |
| V38 | SOC-141 ([#70](https://github.com/ayushrai007/Societix/pull/70)) | `V38__create_gate_visit_hold.sql`: incident holds with forced tenant RLS, and a trigger that keeps a held visitor name |
| V39 | SOC-126 ([#70](https://github.com/ayushrai007/Societix/pull/70)) | `V39__create_vehicle_register.sql`: vehicles per unit with one active registration number per society, and hashed access tags |
| V40 | SOC-127 ([#70](https://github.com/ayushrai007/Societix/pull/70)) | `V40__create_parking.sql`: parking areas, slots and allotments with an exclusion constraint against overlap. Needs V39 |
| V41 | SOC-169 ([#71](https://github.com/ayushrai007/Societix/pull/71)) | `V41__add_committee_posts_and_delegations.sql`: post titles on committee term seats, `committee_delegation` leave covers under forced RLS with a narrow tenant list for the lift job, and the `COMMITTEE_DELEGATION_GRANTED` and `COMMITTEE_DELEGATION_REVOKED` audit actions |
| V42 | SOC-166 ([#72](https://github.com/ayushrai007/Societix/pull/72)) | `V42__create_general_notices.sql`: `governance_notice` (published notices never change; a correction is a new notice) and `governance_notice_delivery` with frozen recipients and read state, both under forced RLS with guard triggers |
| V43 | SOC-109 ([#73](https://github.com/ayushrai007/Societix/pull/73)) | `V43__create_ledger_vouchers.sql`: `ledger_voucher`, `ledger_voucher_line` and `ledger_voucher_series`; `voucher_type`, `voucher_financial_year` and `voucher_number` on `ledger_transaction`, unique per society, type and financial year |
| V44 | SOC-110 ([#74](https://github.com/ayushrai007/Societix/pull/74)) | `V44__add_ledger_account_book.sql`: `ledger_account.book` (`CASH` or `BANK`, assets only; account `1000` is `BANK`), and indexes for the ledger reports |
| V45 | SOC-111 ([#75](https://github.com/ayushrai007/Societix/pull/75)) | `V45__finish_payout_lifecycle.sql`: payout statuses `REJECTED`, `CANCELLED`, `FAILED`, `RETURNED` with closing details and a reversal journal; `payout_provider_event` (unique per provider, merchant reference and event id), `payout_reconciliation_case`, `payout_provider_submission`; two cross-society lookup functions for the webhook and the replay job |
| V46 | SOC-113 ([#76](https://github.com/ayushrai007/Societix/pull/76), stacked on #75) | `V46__create_vendor_bills.sql`: `vendor_bill` (unique per vendor invoice number, immutable amounts, no delete), `payout_allocation` (no bill paid past what it owes), the bill's paid status following its executed payouts, and account `2000` Vendors Payable for every society |
| V47 | SOC-167 ([#77](https://github.com/ayushrai007/Societix/pull/77)) | `V47__create_polls.sql`: `poll` (never binding, never changed except to close once, never deleted) and `poll_response` (one per member or unit key, written only while the poll is open) |
| V48 | SOC-161 ([#79](https://github.com/ayushrai007/Societix/pull/79)) | `V48__create_live_quorum.sql`: society vote weighting, a voter pool and optional quorum per meeting, the voter roll frozen with the notice, attendance, and the `COMMITTEE_ELECTION` meeting type |
| V49 | SOC-182 ([#81](https://github.com/ayushrai007/Societix/pull/81)) | `V49__create_copilot_query_layer.sql`: `copilot_view_ledger_activity`, a `security_invoker` view the runtime role may only read, and `copilot_query_log`, insert-only, with each query's outcome and the SHA-256 and length of its request. It merges after V48 (SOC-161, #79). |
| V50 | SOC-180 ([#82](https://github.com/ayushrai007/Societix/pull/82); merges after SOC-182's V49, [#81](https://github.com/ayushrai007/Societix/pull/81)) | `V50__create_knowledge_index.sql`: the `vector` extension, `knowledge_source` and `knowledge_chunk` with `vector(1024)` embeddings and an HNSW cosine index, read policy `tenant_id IS NULL OR tenant_id = app.tenant_id`, the `knowledge_store_help_chunk` and `knowledge_prune_help_chunks` definer functions, and the first four HELP articles ([API](api/knowledge-index.md)) |
| V51 | SOC-114 ([#83](https://github.com/ayushrai007/Societix/pull/83), stacked on #75; merges after #76's V46 and the V47–V50 PRs) | `V51__create_approval_chains.sql`: `approval_policy` (versioned per subject type), `approval_level` (threshold and required approvals), `approval_round` (pins the policy version, one pending round per subject) and `approval_decision` (round version, the `Idempotency-Key` it was made under, a check that the decider is never the round's maker); forced RLS; the runtime role may update only a round's progress columns |
| V52 | SOC-200 part 2 ([#85](https://github.com/ayushrai007/Societix/pull/85)) | `V52__create_history_imports.sql`: `import_job` (kind, status, version, file SHA-256 and size, creator, counts), `import_ledger_mapping` (source ledger → account, unit or bill head placeholder) and `import_row_error` (location and message only), all with forced RLS and tenant-qualified keys. No file or raw rows yet; SOC-52 storage (#69) has landed, so they can follow. Merges after V51 (#83). |
| V53 | SOC-165 ([#89](https://github.com/ayushrai007/Societix/pull/89)) | `V53__create_society_documents.sql`: document folders with a visibility, documents and their append-only versions with `effective_from` and `superseded_by`, under forced tenant RLS; triggers keep version numbers contiguous, effective dates in order, a version's only change its one-time `superseded_by`, and nothing removable. Uses the existing `DOCUMENT` file purpose, so V37 is unchanged. Runs after V41 to V52 |
| V54 | SOC-260 ([#90](https://github.com/ayushrai007/Societix/pull/90)) | `V54__create_asset_register.sql`: asset categories, assets and an append-only asset history under forced tenant RLS |
| V55 | SOC-125 ([#88](https://github.com/ayushrai007/Societix/pull/88)) | `V55__create_workers.sql`: workers, assignments, credentials, entries and request outcomes |
| V56 | SOC-162 ([#91](https://github.com/ayushrai007/Societix/pull/91)) | `V56__create_secret_e_voting.sql`: `governance_resolution` (only on a frozen voter roll, never changed except to close once), `governance_ballot_participation` (who voted: one per roll line and one per unit), `governance_ballot` (what was voted: choice, weight, nonce and a commitment the database checks; no voter, unit, time or sequence; the runtime role may insert but never read it), `governance_resolution_tally` (written once at the close, checked against the ballots), `governance_ballot_rejection` (refused casts, never the choice), a commit-time check that ballots and participations balance, the read functions for a closed resolution's ballots and for one receipt, and the `RESOLUTION_OPENED`, `VOTE_REJECTED` and `RESOLUTION_TALLIED` audit actions. V51 to V55 are reserved by open PRs (#83, #85, #89, #90, #88), so this merges after V55. |
| V66 | SOC-162 follow-up (stacked on [#91](https://github.com/ayushrai007/Societix/pull/91); merges after V65, since V63 to V65 are taken by other follow-ups) | `V66__add_resolution_pass_rules.sql`: the pass rule on `governance_resolution` (`pass_rule` and `pass_base` required, `pass_numerator`, `pass_denominator`; checked in shape; every resolution a 2- or 3-option motion) and `quorum_required` (the meeting's frozen quorum, checked against the roll on insert), both frozen by V56's guard trigger (replaced with those columns added), a required `outcome` on `governance_resolution_tally`, the `governance_pass_outcome` function (the rule holds and `roll weight > 0 AND turnout >= quorum`) and a tally trigger that refuses an outcome the rule and quorum do not give or a roll weight that is not the frozen roll's ([API](api/e-voting.md#pass-rules)) |
| V68 | SOC-163 (stacked on #99, the V66 pass rules, itself stacked on [#91](https://github.com/ayushrai007/Societix/pull/91); merges after V67, since V61 to V67 are reserved by open PRs) | `V68__add_resolution_fund_spending.sql`: `ledger_fund_balance(tenant, account)` (credits less debits of an account's posted entries, `SECURITY INVOKER` so RLS applies; treasury's `FundBalances` reads it too), `governance_resolution.spend_minor` (the declared total, frozen by V66's resolution guard, replaced with it added), `governance_resolution_spend` (one line per fund: forced RLS, tenant-qualified keys to the resolution and `ledger_account`; a guard copies the account's code and name, reads the balance and its time from the ledger, refuses a non-fund or inactive account, a line over the balance, a line past the declared total or on a closed resolution, and any change or delete; a deferred check that the lines add up to `spend_minor` at commit), and the `RESOLUTION_SPENDING_FROZEN` audit action ([API](api/e-voting.md#spending-from-a-fund-soc-163)) |

### Order of the reserved versions

V1 through V55 have landed. The open PRs hold the next numbers, and they merge in this order on
every shared database:

**V56 (#91) → V57 (#93) → V58 (#94) → V59 (#96) → V60 (#97)**

**Why.** The backend keeps Flyway's defaults: `application.yml` sets neither `out-of-order` (default
`false`) nor `validate-on-migrate` (default `true`). If a database has already run V18 and V17 then
appears, Flyway does not run it. Validation fails with `Detected resolved migration not applied to
database`, and the application does not start.

**`outOfOrder` stays off.** Turning it on would let environments run the same files in different
orders. Do not use it, or `ignoreMigrationPatterns`, to get past this error.

**If a reservation lapses.** A reservation holds a number only while no higher version has landed.
Once a higher version is on `master`, the lower number is lost, even if its PR is ready:

1. Before it merges, the waiting PR renames its migration to the next free version. That is above
   every version on `master` and every number reserved in the table.
2. The same PR updates this table and every mention of the old number in its code, tests and docs.
3. Any developer database that already ran the old number must be recreated, because Flyway finds an
   applied version that no longer has a file.

For example, if #32 (V18) merges before #43, SOC-100 part 2A can no longer use V17. #44 depends on #43,
so it must then move above part 2A's new number. In the same way, if #44 (V22) merges before V18 to
V21, every one of those still waiting takes a new number.

**CI does not catch this.** Its tests migrate an empty database, where all the files run in order
whatever order they merged in. Whoever merges a migration must check this table first.

**New work takes V61 or later.** Once a migration is merged, a change to its schema is always a new migration.
**Other merge constraints:**
- #93 (V57) is stacked on #89 (V53), #96 (V59) and #97
  (V60) are stacked on #94, which now targets `master`. Each is retargeted to `master` once the PR below it merges.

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
2. Check the reserved versions above, then create a new file with the next free number, e.g.
   `V2__create_society_table.sql`.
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
  `society`) may be referenced by `id` alone. `TenantForeignKeyTest` (SOC-44, review item PLT-23) reads every
  foreign key from `pg_constraint` after all migrations and fails the build on one that leaves `tenant_id` out.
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
reader exists with unsafe attributes, startup fails closed. `infra/postgres/initdb/20-create-vector-extension.sh`
creates the pgvector extension, which only a superuser can create; other environments create it
before V50 (SOC-180), and V50's `CREATE EXTENSION IF NOT EXISTS vector` then does nothing. V5 grants it `SELECT` only on `outbox`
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
