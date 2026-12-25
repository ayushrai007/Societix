package com.societix;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** SOC-42: V32 must name the record of every existing audit entry under a non-superuser, non-BYPASSRLS deployer. */
@Testcontainers
class AuditFilterMigrationIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();
    static final String DEPLOYER = "societix_audit_deployer";
    static final String SOCIETY = "44444444-4444-4444-4444-444444444444";
    static final UUID PAYOUT = UUID.fromString("66666666-6666-6666-6666-666666666666");

    @Test
    void existingEntriesNameTheirRecordAndTheChainStillVerifies() throws Exception {
        flyway(POSTGRES.getUsername(), POSTGRES.getPassword(), "24").migrate();
        try (Connection c = owner(); Statement s = c.createStatement()) {
            s.execute("CREATE ROLE " + DEPLOYER + " LOGIN PASSWORD 'deployer' NOSUPERUSER NOBYPASSRLS");
            s.execute("GRANT societix_outbox_queue_reader TO " + DEPLOYER);
            s.execute("DO $$ BEGIN EXECUTE format('ALTER DATABASE %I OWNER TO " + DEPLOYER + "', current_database()); END $$");
            s.execute("DO $$ DECLARE r record; BEGIN "
                    + "FOR r IN SELECT c.oid::regclass AS n FROM pg_class c JOIN pg_namespace s ON s.oid = c.relnamespace "
                    + "WHERE s.nspname = 'public' AND c.relkind IN ('r','p') LOOP "
                    + "EXECUTE format('ALTER TABLE %s OWNER TO " + DEPLOYER + "', r.n); END LOOP; "
                    + "FOR r IN SELECT p.oid::regprocedure AS n FROM pg_proc p JOIN pg_namespace s ON s.oid = p.pronamespace "
                    + "WHERE s.nspname = 'public' AND p.proowner = (SELECT oid FROM pg_roles WHERE rolname = current_user) LOOP "
                    + "EXECUTE format('ALTER FUNCTION %s OWNER TO " + DEPLOYER + "', r.n); END LOOP; END $$");
            s.execute("INSERT INTO society(id, tenant_id, name, address, state) VALUES ('" + SOCIETY + "', '" + SOCIETY
                    + "', 'Existing', 'Test address', 'MH')");
            s.execute("SELECT set_config('app.tenant_id', '" + SOCIETY + "', false)");
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(c, true));
            UUID vendor = VendorTestData.vendorWithBankAccount(jdbc, UUID.fromString(SOCIETY), "Existing vendor");
            UUID revision = jdbc.queryForObject("SELECT id FROM vendor_bank_revision WHERE vendor_id = ?", UUID.class, vendor);
            jdbc.update("""
                    INSERT INTO vendor_payout (id, tenant_id, vendor_id, vendor_reference, payout_date,
                        base_amount_minor, gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key)
                    VALUES (?, ?::uuid, ?, 'vendor', '2026-06-01', 100, 0, 0, ?, 'existing')
                    """, PAYOUT, SOCIETY, vendor, UUID.randomUUID());
            // A revocation entry, whose operation ID is derived from the payout and the bank revision.
            jdbc.update("INSERT INTO audit_log (tenant_id, action, operation_id) VALUES (?::uuid, 'PAYOUT_APPROVAL_REVOKED', "
                    + "md5('payout-approval-revoked:' || ? || ':' || ?)::uuid)", SOCIETY, PAYOUT.toString(), revision.toString());
            jdbc.update("INSERT INTO audit_log (tenant_id, action, operation_id) VALUES (?::uuid, 'DATA_DELETED', ?)",
                    SOCIETY, UUID.randomUUID());
        }

        flyway(DEPLOYER, "deployer", "latest").migrate();

        try (Connection c = owner(); Statement s = c.createStatement()) {
            assertThat(scalar(s, "select string_agg(action || ':' || coalesce(resource_type, '-') || ':' "
                    + "|| coalesce(resource_id::text, '-'), ',' order by chain_position) from audit_log"))
                    .isEqualTo("VENDOR_BANK_REVISION_PROPOSED:vendor_bank_revision:" + scalar(s, "select id::text from vendor_bank_revision")
                            + ",PAYOUT_REQUESTED:vendor_payout:" + PAYOUT
                            + ",PAYOUT_APPROVAL_REVOKED:vendor_payout:" + PAYOUT
                            + ",DATA_DELETED:-:-");
            assertThat(scalar(s, "select count(*) from audit_log where actor_membership_id is not null")).isEqualTo(0L);
            assertThat(scalar(s, "select bool_and(entry_hash = audit_entry_hash(previous_hash, tenant_id, chain_position, "
                    + "operation_id, recorded_at, action)) from audit_log")).isEqualTo(true);
            // Entries from before the migration keep the version 1 hash; the next one is version 2 and still chains.
            assertThat(scalar(s, "select string_agg(hash_version::text, ',' order by chain_position) from audit_log"))
                    .isEqualTo("1,1,1,1");
            s.execute("SELECT set_config('app.tenant_id', '" + SOCIETY + "', false)");
            s.execute("INSERT INTO audit_log (tenant_id, action, operation_id) VALUES ('" + SOCIETY
                    + "', 'DATA_DELETED', gen_random_uuid())");
            assertThat(scalar(s, "select hash_version || ':' || (entry_hash = audit_entry_hash_v2(previous_hash, "
                    + "tenant_id, chain_position, operation_id, recorded_at, action, actor_membership_id, "
                    + "resource_type, resource_id))::text from audit_log where chain_position = 5"))
                    .isEqualTo("2:true");
            assertThat(scalar(s, "select tgenabled::text from pg_trigger where tgname = 'audit_log_immutable'")).isEqualTo("O");
            assertThat(scalar(s, "select relforcerowsecurity from pg_class where relname = 'vendor_payout'")).isEqualTo(true);
            assertThat(scalar(s, "select relforcerowsecurity from pg_class where relname = 'audit_log'")).isEqualTo(true);
            assertThat(scalar(s, "select relforcerowsecurity from pg_class where relname = 'society_membership'"))
                    .isEqualTo(true);
        }
    }

    private static Flyway flyway(String user, String password, String target) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), user, password)
                .placeholders(java.util.Map.of("app_runtime_role", TestcontainersConfiguration.APP_RUNTIME_ROLE))
                .target(target)
                .load();
    }

    private static Connection owner() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Object scalar(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getObject(1);
        }
    }
}
