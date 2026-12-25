package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * SOC-112: V23 must back-fill one vendor per free-text payout reference under a non-superuser,
 * non-BYPASSRLS migration role, keep vendor_reference as the display text, and leave legacy approved
 * payouts unable to move on until they are approved again against a bank account.
 */
@Testcontainers
class VendorMigrationIT {
    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();
    static final String DEPLOYER = "societix_vendor_deployer";
    static final String SOCIETY_A = "11111111-1111-1111-1111-111111111111";
    static final String SOCIETY_B = "22222222-2222-2222-2222-222222222222";

    @Test
    void existingPayoutsGetOneVendorPerReferenceUnderANonSuperuserRole() throws Exception {
        flyway(POSTGRES.getUsername(), POSTGRES.getPassword(), "22").migrate();
        try (Connection c = owner(); Statement s = c.createStatement()) {
            s.execute("CREATE ROLE " + DEPLOYER + " LOGIN PASSWORD 'deployer' NOSUPERUSER NOBYPASSRLS");
            s.execute("GRANT societix_outbox_queue_reader TO " + DEPLOYER);
            s.execute("DO $$ BEGIN EXECUTE format('ALTER DATABASE %I OWNER TO " + DEPLOYER + "', current_database()); END $$");
            s.execute("DO $$ DECLARE r record; BEGIN "
                    + "FOR r IN SELECT c.oid::regclass AS n, c.relkind FROM pg_class c JOIN pg_namespace s ON s.oid = c.relnamespace "
                    // Identity sequences follow their table's owner.
                    + "WHERE s.nspname = 'public' AND c.relkind IN ('r','p') LOOP "
                    + "EXECUTE format('ALTER TABLE %s OWNER TO " + DEPLOYER + "', r.n); END LOOP; "
                    + "FOR r IN SELECT p.oid::regprocedure AS n FROM pg_proc p JOIN pg_namespace s ON s.oid = p.pronamespace "
                    + "WHERE s.nspname = 'public' AND p.proowner = (SELECT oid FROM pg_roles WHERE rolname = current_user) LOOP "
                    + "EXECUTE format('ALTER FUNCTION %s OWNER TO " + DEPLOYER + "', r.n); END LOOP; END $$");
            for (String society : new String[] {SOCIETY_A, SOCIETY_B}) {
                s.execute("INSERT INTO society(id, tenant_id, name, address, state) VALUES ('" + society + "', '"
                        + society + "', 'Existing " + society + "', 'Test address', 'MH')");
            }
            payout(s, SOCIETY_A, "Sparkle Housekeeping", "a-1", false);
            payout(s, SOCIETY_A, "  Sparkle Housekeeping ", "a-2", false);
            payout(s, SOCIETY_A, "Lift Care", "a-3", true);
            payout(s, SOCIETY_B, "Sparkle Housekeeping", "b-1", false);
            // SOC-164 contracts: one matches a payout reference, one names a vendor with no payouts yet.
            contract(s, SOCIETY_A, " Sparkle Housekeeping", "c-1");
            contract(s, SOCIETY_A, "Garden Works", "c-2");
        }

        flyway(DEPLOYER, "deployer", "latest").migrate();

        try (Connection c = owner(); Statement s = c.createStatement()) {
            assertThat(scalar(s, "select count(*) from vendor where tenant_id = '" + SOCIETY_A + "'")).isEqualTo(3L);
            assertThat(scalar(s, "select count(*) from vendor where tenant_id = '" + SOCIETY_B + "'")).isEqualTo(1L);
            assertThat(scalar(s, "select count(*) from vendor_payout where vendor_id is null")).isEqualTo(0L);
            assertThat(scalar(s, "select count(distinct vendor_id) from vendor_payout where tenant_id = '" + SOCIETY_A
                    + "' and idempotency_key in ('a-1', 'a-2')")).isEqualTo(1L);
            assertThat(scalar(s, "select count(*) from vendor_payout p join vendor v "
                    + "on v.tenant_id = p.tenant_id and v.id = p.vendor_id "
                    + "where v.display_name <> btrim(p.vendor_reference)")).isEqualTo(0L);
            assertThat(scalar(s, "select count(*) from vendor_contract where vendor_id is null")).isEqualTo(0L);
            assertThat(scalar(s, "select count(*) from vendor_contract c join vendor_payout p "
                    + "on p.tenant_id = c.tenant_id and p.vendor_id = c.vendor_id "
                    + "where c.scope = 'c-1' and p.idempotency_key in ('a-1', 'a-2')")).isEqualTo(2L);
            assertThat(scalar(s, "select v.display_name from vendor_contract c join vendor v "
                    + "on v.tenant_id = c.tenant_id and v.id = c.vendor_id where c.scope = 'c-2'"))
                    .isEqualTo("Garden Works");
            assertThat(scalar(s, "select vendor_reference from vendor_payout where idempotency_key = 'a-2'"))
                    .isEqualTo("  Sparkle Housekeeping ");
            assertThat(scalar(s, "select string_agg(distinct category || ':' || status, ',') from vendor"))
                    .isEqualTo("UNCATEGORISED:ACTIVE");
            assertThat(scalar(s, "select to_regprocedure('backfill_vendor_master()') is null")).isEqualTo(true);
            assertThat(scalar(s, "select not has_table_privilege('societix_outbox_queue_reader', 'vendor', 'SELECT')"
                    + " and not has_table_privilege('societix_outbox_queue_reader', 'vendor_payout', 'SELECT')"
                    + " and not has_column_privilege('societix_outbox_queue_reader', 'vendor_payout', 'vendor_id', 'UPDATE')"
                    + " and not has_table_privilege('societix_outbox_queue_reader', 'vendor_contract', 'SELECT')"
                    + " and not has_column_privilege('societix_outbox_queue_reader', 'vendor_contract', 'vendor_id', 'UPDATE')"
                    + " and not has_schema_privilege('societix_outbox_queue_reader', 'public', 'CREATE')"))
                    .isEqualTo(true);
            assertThat(scalar(s, "select tgenabled::text from pg_trigger where tgname = 'vendor_payout_transition'"))
                    .isEqualTo("O");

            // A payout approved before V23 has no bank snapshot, so it cannot be submitted as it is.
            assertThatThrownBy(() -> s.executeUpdate(
                            "update vendor_payout set status = 'SUBMITTED', submitted_at = now() "
                                    + "where idempotency_key = 'a-3'"))
                    .isInstanceOfSatisfying(SQLException.class, failure ->
                            assertThat(failure.getSQLState()).isEqualTo("23514"));
        }
    }

    private static void payout(Statement s, String society, String reference, String key, boolean approved)
            throws SQLException {
        s.execute("INSERT INTO vendor_payout(id, tenant_id, vendor_reference, payout_date, base_amount_minor, "
                + "gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key, status, checker_id, approved_at) "
                + "VALUES (gen_random_uuid(), '" + society + "', '" + reference + "', '2026-06-01', 100, 0, 0, "
                + "gen_random_uuid(), '" + key + "', '" + (approved ? "APPROVED" : "REQUESTED") + "', "
                + (approved ? "gen_random_uuid(), now()" : "NULL, NULL") + ")");
    }

    private static void contract(Statement s, String society, String reference, String scope) throws SQLException {
        String member = java.util.UUID.randomUUID().toString();
        String account = java.util.UUID.randomUUID().toString();
        s.execute("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES ('" + account
                + "', 'migration-" + account + "', '\\x01')");
        s.execute("INSERT INTO society_membership(id, tenant_id, identity_id, membership_type, status) VALUES ('"
                + member + "', '" + society + "', '" + account + "', 'RESIDENT', 'APPROVED')");
        s.execute("INSERT INTO vendor_contract(id, tenant_id, vendor_reference, vendor_name, scope, "
                + "contract_value_minor, starts_on, renewal_type, created_by_membership_id) VALUES (gen_random_uuid(), '"
                + society + "', '" + reference + "', '" + reference + "', '" + scope + "', 100, '2026-04-01', 'NONE', '"
                + member + "')");
    }

    private static Connection owner() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Object scalar(Statement s, String sql) throws SQLException {
        try (var r = s.executeQuery(sql)) {
            assertThat(r.next()).isTrue();
            return r.getObject(1);
        }
    }

    private static Flyway flyway(String user, String password, String target) {
        return Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), user, password)
                .placeholders(Map.of("app_runtime_role", TestcontainersConfiguration.APP_RUNTIME_ROLE))
                .target(target).load();
    }
}
