package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * SOC-5 acceptance tests, run against a real PostgreSQL container.
 *
 * <ul>
 *   <li>"Flyway runs migrations on app startup" — {@link #flywayRunsMigrationsOnApplicationStartup()}</li>
 *   <li>"a sample V1 migration applies cleanly" — {@link #baselineV1MigrationAppliesCleanly()}</li>
 *   <li>"the Society table and RLS policy are stored by Flyway" — {@link #societyMigrationAppliesCleanly()}</li>
 *   <li>"the outbox table and its RLS policy are stored by Flyway" — {@link #outboxMigrationAppliesCleanly()}</li>
 *   <li>"outbox dispatch infrastructure is migrated" — {@link #outboxDispatchMigrationAppliesCleanly()}</li>

 * </ul>
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class FlywayMigrationTest {

    private final Flyway flyway;
    private final JdbcTemplate jdbcTemplate;
    private final PostgreSQLContainer postgres;

    @Autowired
    FlywayMigrationTest(Flyway flyway, PostgreSQLContainer postgres) {
        this.flyway = flyway;
        this.postgres = postgres;
        // Migration metadata is read as the owner role Flyway migrates with: the application's
        // runtime role has no access to flyway_schema_history.
        this.jdbcTemplate = new JdbcTemplate(flyway.getConfiguration().getDataSource());

    }

    @Test
    void flywayRunsMigrationsOnApplicationStartup() {
        // Nothing in this test calls migrate(): the history table exists only because
        // Flyway ran while the application context started.
        Integer historyTables = jdbcTemplate.queryForObject(
                "select count(*) from information_schema.tables where table_name = 'flyway_schema_history'",
                Integer.class);
        assertThat(historyTables).isEqualTo(1);

        assertThat(flyway.info().pending()).isEmpty();
        assertThat(flyway.info().current()).isNotNull();
    }

    @Test
    void baselineV1MigrationAppliesCleanly() {
        MigrationInfo baseline = appliedMigration("1", "V1__baseline.sql");
        assertThat(baseline.getDescription()).isEqualTo("baseline");

        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
    }

    @Test
    void societyMigrationAppliesCleanly() {
        appliedMigration("2", "V2__create_society.sql");
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from information_schema.columns where table_name = 'society' and column_name in ('id', 'tenant_id', 'name', 'address', 'state')",
                        Integer.class))
                .isEqualTo(5);
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_policies where tablename = 'society' and policyname = 'society_tenant_isolation'",
                        Integer.class))
                .isEqualTo(1);
    }

    @Test
    void outboxMigrationAppliesCleanly() {
        appliedMigration("4", "V4__create_outbox.sql");
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from information_schema.columns where table_name = 'outbox' "
                                + "and column_name in ('id', 'tenant_id', 'event_type', 'payload', 'created_at', 'processed_at', 'attempts')",
                        Integer.class))
                .isEqualTo(7);
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_policies where tablename = 'outbox' "
                                + "and policyname = 'outbox_tenant_isolation'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select relrowsecurity and relforcerowsecurity from pg_class where oid = 'outbox'::regclass",
                        Boolean.class))
                .isTrue();
    }

    @Test
    void outboxDispatchMigrationAppliesCleanly() {
        appliedMigration("5", "V5__configure_outbox_dispatch.sql");
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from information_schema.columns where table_name = 'outbox' "
                                + "and column_name = 'next_attempt_at'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select relrowsecurity and relforcerowsecurity from pg_class "
                                + "where oid = 'outbox_handler_receipt'::regclass",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_policies where tablename = 'outbox_handler_receipt' "
                                + "and policyname = 'outbox_handler_receipt_tenant_isolation'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from information_schema.tables where table_name = 'shedlock'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_proc where proname = 'outbox_pending_tenants'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select has_function_privilege('societix_app', 'outbox_pending_tenants(integer)', 'EXECUTE')",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select has_table_privilege('societix_outbox_queue_reader', 'outbox', 'SELECT') "
                                + "and not has_table_privilege('societix_outbox_queue_reader', 'society', 'SELECT')",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select not rolsuper and not rolcanlogin and rolbypassrls "
                                + "and not rolcreatedb and not rolcreaterole and not rolreplication "
                                + "from pg_roles where rolname = 'societix_outbox_queue_reader'",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select exists (select 1 from pg_auth_members "
                                + "where roleid = 'societix_outbox_queue_reader'::regrole "
                                + "and member = current_user::regrole)",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select not rolsuper and not rolbypassrls "
                                + "from pg_roles where rolname = 'societix_app'",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from information_schema.columns where table_name = 'outbox' "
                                + "and column_name = 'failed_at'",
                        Integer.class))
                .isEqualTo(1);
    }

    @Test
    void residentNotificationMigrationCreatesForcedRlsAndInboxIndex() {
        appliedMigration("10", "V10__create_resident_notifications.sql");
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from information_schema.columns where table_name = 'resident_notification' "
                                + "and column_name in ('id', 'tenant_id', 'event_id', 'resident_id', 'title', 'body', 'created_at')",
                        Integer.class))
                .isEqualTo(7);
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_policies where tablename = 'resident_notification' "
                                + "and policyname = 'resident_notification_tenant_isolation'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select relrowsecurity and relforcerowsecurity from pg_class "
                                + "where oid = 'resident_notification'::regclass",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_indexes where tablename = 'resident_notification' "
                                + "and indexname = 'resident_notification_inbox_idx'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from information_schema.columns where table_name = 'whatsapp_delivery_attempt' "
                                + "and column_name in ('tenant_id', 'event_id', 'state', 'provider_message_id', 'created_at', 'updated_at')",
                        Integer.class))
                .isEqualTo(6);
        assertThat(jdbcTemplate.queryForObject(
                        "select relrowsecurity and relforcerowsecurity from pg_class "
                                + "where oid = 'whatsapp_delivery_attempt'::regclass",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_policies where tablename = 'whatsapp_delivery_attempt' "
                                + "and policyname = 'whatsapp_delivery_attempt_tenant_isolation'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select has_table_privilege('societix_app', 'whatsapp_delivery_attempt', 'SELECT') "
                                + "and has_table_privilege('societix_app', 'whatsapp_delivery_attempt', 'INSERT') "
                                + "and has_table_privilege('societix_app', 'whatsapp_delivery_attempt', 'UPDATE')",
                        Boolean.class))
                .isTrue();
    }

    @Test
    void committeeHandoverMigrationCreatesForcedRlsTablesAndAuditActions() {
        appliedMigration("20", "V20__create_committee_handover.sql");
        var tables = java.util.List.of("vendor_contract", "bank_account", "bank_signatory", "committee_term",
                "committee_term_seat", "committee_handover", "committee_handover_signatory_plan",
                "committee_handover_pack", "committee_access_change", "committee_handover_acknowledgement",
                "ticket", "ticket_event");
        for (String table : tables) {
            assertThat(jdbcTemplate.queryForObject(
                            "select relrowsecurity and relforcerowsecurity from pg_class where oid = ?::regclass",
                            Boolean.class, table))
                    .as("forced RLS on %s", table)
                    .isTrue();
            assertThat(jdbcTemplate.queryForObject(
                            "select has_table_privilege('societix_app', ?, 'DELETE')", Boolean.class, table))
                    .as("no DELETE on %s", table)
                    .isFalse();
        }
        assertThat(jdbcTemplate.queryForObject(
                        "select pg_get_constraintdef(oid) from pg_constraint where conname = 'audit_log_action_check'",
                        String.class))
                .contains("COMMITTEE_ACCESS_TRANSFERRED", "BANK_SIGNATORIES_CHANGED");
    }

    @Test
    void notificationDeliveryAttemptMigrationCreatesForcedRlsAndUniqueEventChannelKey() {
        appliedMigration("14", "V14__create_notification_delivery_attempts.sql");
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from information_schema.columns where table_name = 'notification_delivery_attempt' "
                                + "and column_name in ('tenant_id', 'event_id', 'channel_key', 'status', 'attempted_at', 'delivered_at', 'updated_at')",
                        Integer.class))
                .isEqualTo(7);
        assertThat(jdbcTemplate.queryForObject(
                        "select relrowsecurity and relforcerowsecurity from pg_class "
                                + "where oid = 'notification_delivery_attempt'::regclass",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_policies where tablename = 'notification_delivery_attempt' "
                                + "and policyname = 'notification_delivery_attempt_tenant_isolation'",
                        Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                        "select has_table_privilege('societix_app', 'notification_delivery_attempt', 'SELECT') "
                                + "and has_table_privilege('societix_app', 'notification_delivery_attempt', 'INSERT') "
                                + "and has_table_privilege('societix_app', 'notification_delivery_attempt', 'UPDATE')",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_constraint where conname = 'notification_delivery_attempt_pk' "
                                + "and conrelid = 'notification_delivery_attempt'::regclass",
                        Integer.class))
                .isEqualTo(1);
    }

    /** SOC-160: every new society-owned table has forced RLS, and issued notices are append-only. */
    @Test
    void meetingNoticeMigrationCreatesForcedRlsTablesAndAppendOnlyNotices() {
        appliedMigration("19", "V19__create_meeting_notices_and_channel_preferences.sql");
        for (String table : List.of(
                "resident_notification_preference",
                "governance_notice_policy",
                "governance_meeting",
                "governance_meeting_notice",
                "governance_notice_recipient")) {
            assertThat(jdbcTemplate.queryForObject(
                            "select relrowsecurity and relforcerowsecurity from pg_class where oid = ?::regclass",
                            Boolean.class,
                            table))
                    .as(table)
                    .isTrue();
            assertThat(jdbcTemplate.queryForObject(
                            "select count(*) from pg_policies where tablename = ? and policyname = ?",
                            Integer.class,
                            table,
                            table + "_tenant_isolation"))
                    .as(table)
                    .isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                            "select has_table_privilege('societix_app', ?, 'SELECT') "
                                    + "and has_table_privilege('societix_app', ?, 'INSERT') "
                                    + "and not has_table_privilege('societix_app', ?, 'DELETE')",
                            Boolean.class,
                            table,
                            table,
                            table))
                    .as(table)
                    .isTrue();
        }
        for (String appendOnly : List.of("governance_meeting_notice", "governance_notice_recipient")) {
            assertThat(jdbcTemplate.queryForObject(
                            "select has_table_privilege('societix_app', ?, 'UPDATE')", Boolean.class, appendOnly))
                    .as(appendOnly)
                    .isFalse();
            assertThat(jdbcTemplate.queryForObject(
                            "select count(*) from pg_trigger where tgrelid = ?::regclass and tgname = ?",
                            Integer.class,
                            appendOnly,
                            appendOnly + "_immutable"))
                    .as(appendOnly)
                    .isEqualTo(1);
        }
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_constraint where conname = 'governance_notice_recipient_pk' "
                                + "and conrelid = 'governance_notice_recipient'::regclass",
                        Integer.class))
                .isEqualTo(1);
    }

    @Test
    void gateMigrationCreatesForcedRlsAndPoliciesForEveryTable() {
        appliedMigration("18", "V18__create_gate_operations.sql");
        for (String table : List.of("gate_entry_point", "gate_device", "gate_guard_shift", "gate_policy",
                "gate_visit", "gate_operation", "gate_visit_recipient", "gate_delivery_preference", "gate_parcel")) {
            assertThat(jdbcTemplate.queryForObject("""
                    SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE oid = to_regclass(?)
                    """, Boolean.class, table)).isTrue();
            assertThat(jdbcTemplate.queryForObject("""
                    SELECT count(*) FROM pg_policies
                    WHERE schemaname = current_schema() AND tablename = ? AND policyname = ?
                    """, Integer.class, table, table + "_tenant")).isEqualTo(1);
        }
    }

    @Test
    void accountingPeriodMigrationForcesRlsAndKeepsPrivilegesNarrow() {
        appliedMigration("17", "V17__create_accounting_period_lifecycle.sql");
        assertThat(jdbcTemplate.queryForObject(
                        "select count(*) from pg_class join pg_policies on tablename = relname "
                                + "where relname in ('accounting_financial_year', 'accounting_period_request', "
                                + "'accounting_period_policy', 'accounting_period_event') "
                                + "and relrowsecurity and relforcerowsecurity and policyname = 'tenant_isolation'",
                        Integer.class))
                .isEqualTo(4);
        for (String table : List.of("accounting_period", "accounting_financial_year", "accounting_period_request",
                "accounting_period_policy", "accounting_period_event")) {
            // Column grants do not count as a table-level UPDATE privilege.
            assertThat(jdbcTemplate.queryForObject(
                            "select has_table_privilege('societix_app', ?, 'SELECT') "
                                    + "and has_table_privilege('societix_app', ?, 'INSERT') "
                                    + "and not has_table_privilege('societix_app', ?, 'UPDATE, DELETE, TRUNCATE')",
                            Boolean.class,
                            table, table, table))
                    .as(table)
                    .isTrue();
        }
        assertThat(jdbcTemplate.queryForObject(
                        "select not has_any_column_privilege('societix_app', 'accounting_period_policy', 'UPDATE') "
                                + "and not has_any_column_privilege('societix_app', 'accounting_period_event', 'UPDATE') "
                                + "and not has_any_column_privilege('societix_app', 'ledger_transaction', 'UPDATE') "
                                + "and not has_column_privilege('societix_app', 'society', 'onboarding_period_mode', 'UPDATE')",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        // V29's identity_memberships function, owned by the queue reader, lists society
                        // names, so the reader may read society id and name and no other column.
                        "select has_column_privilege('societix_outbox_queue_reader', 'society', 'id', 'SELECT') "
                                + "and not has_column_privilege('societix_outbox_queue_reader', 'society', 'address', 'SELECT') "
                                + "and not has_column_privilege('societix_outbox_queue_reader', 'society', 'state', 'SELECT') "
                                + "and not has_table_privilege('societix_outbox_queue_reader', 'accounting_period', 'SELECT') "
                                + "and not has_table_privilege('societix_outbox_queue_reader', 'outbox', 'INSERT') "
                                + "and not has_schema_privilege('societix_outbox_queue_reader', 'public', 'CREATE')",
                        Boolean.class))
                .isTrue();
    }

    @Test
    void accountingPeriodCloseMigrationAddsGuardsWithoutWideningPrivileges() {
        appliedMigration("22", "V22__guard_accounting_period_close.sql");
        assertThat(jdbcTemplate.queryForList(
                        "select tgname from pg_trigger where tgname like 'accounting_%_transition_guard' "
                                + "and tgenabled = 'O' order by tgname",
                        String.class))
                .containsExactly("accounting_financial_year_transition_guard", "accounting_period_transition_guard");
        assertThat(jdbcTemplate.queryForObject(
                        "select not has_any_column_privilege('societix_app', 'accounting_period_event', 'UPDATE')",
                        Boolean.class))
                .isTrue();
    }

    @Test
    void outboxMigrationFailsWhenQueueReaderHasRoleCreationPrivileges() {
        String guardTestDatabase = "societix_outbox_attr_guard_test";
        jdbcTemplate.execute("ALTER ROLE societix_outbox_queue_reader CREATEROLE");
        try {
            jdbcTemplate.execute("DROP DATABASE IF EXISTS " + guardTestDatabase);
            jdbcTemplate.execute("CREATE DATABASE " + guardTestDatabase);
            String testJdbcUrl = postgres.getJdbcUrl().replace(
                    "/" + postgres.getDatabaseName(), "/" + guardTestDatabase);
            Flyway guardTestFlyway = Flyway.configure()
                    .dataSource(testJdbcUrl, postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration")
                    .placeholders(flyway.getConfiguration().getPlaceholders())
                    .load();

            assertThatThrownBy(guardTestFlyway::migrate)
                    .rootCause()
                    .hasMessageContaining("NOCREATEROLE NOREPLICATION");
        } finally {
            jdbcTemplate.execute("ALTER ROLE societix_outbox_queue_reader NOCREATEROLE");
            jdbcTemplate.execute("DROP DATABASE IF EXISTS " + guardTestDatabase);
        }
    }

    @Test
    void outboxMigrationFailsWhenQueueReaderIsSuperuser() {
        String guardTestDatabase = "societix_outbox_guard_test";
        jdbcTemplate.execute("ALTER ROLE societix_outbox_queue_reader SUPERUSER");
        try {
            jdbcTemplate.execute("DROP DATABASE IF EXISTS " + guardTestDatabase);
            jdbcTemplate.execute("CREATE DATABASE " + guardTestDatabase);
            String testJdbcUrl = postgres.getJdbcUrl().replace(
                    "/" + postgres.getDatabaseName(), "/" + guardTestDatabase);
            Flyway guardTestFlyway = Flyway.configure()
                    .dataSource(testJdbcUrl, postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration")
                    .placeholders(flyway.getConfiguration().getPlaceholders())
                    .load();

            assertThatThrownBy(guardTestFlyway::migrate)
                    .rootCause()
                    .hasMessageContaining("must be NOLOGIN NOSUPERUSER BYPASSRLS");
        } finally {
            jdbcTemplate.execute("ALTER ROLE societix_outbox_queue_reader NOSUPERUSER");
            jdbcTemplate.execute("DROP DATABASE IF EXISTS " + guardTestDatabase);
        }
    }

    @Test
    void storedFileMigrationForcesTenantIsolationAndKeepsRowsUndeletable() {
        appliedMigration("37", "V37__create_stored_file.sql");
        assertThat(jdbcTemplate.queryForObject(
                        "select relrowsecurity and relforcerowsecurity from pg_class where relname = 'stored_file'",
                        Boolean.class))
                .isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "select has_table_privilege('societix_app', 'stored_file', 'SELECT') "
                                + "and has_table_privilege('societix_app', 'stored_file', 'INSERT') "
                                + "and not has_table_privilege('societix_app', 'stored_file', 'UPDATE, DELETE, TRUNCATE') "
                                + "and has_column_privilege('societix_app', 'stored_file', 'status', 'UPDATE') "
                                + "and not has_column_privilege('societix_app', 'stored_file', 'object_key', 'UPDATE') "
                                + "and not has_column_privilege('societix_app', 'stored_file', 'created_by', 'UPDATE') "
                                + "and not has_column_privilege('societix_app', 'stored_file', 'purpose', 'UPDATE') "
                                + "and not has_table_privilege('societix_outbox_queue_reader', 'stored_file', 'SELECT') "
                                + "and not has_schema_privilege('societix_outbox_queue_reader', 'public', 'CREATE')",
                        Boolean.class))
                .isTrue();
    }

    private MigrationInfo appliedMigration(String version, String script) {
        List<MigrationInfo> matching = Arrays.stream(flyway.info().applied())
                .filter(migration -> migration.getVersion() != null
                        && migration.getVersion().getVersion().equals(version))
                .toList();
        assertThat(matching).singleElement().satisfies(migration -> {
            assertThat(migration.getScript()).isEqualTo(script);
            assertThat(migration.getState()).isEqualTo(MigrationState.SUCCESS);
        });
        return matching.getFirst();
    }

}
