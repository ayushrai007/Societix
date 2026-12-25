package com.societix;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** SOC-15: V29 must select each existing member's society under a non-superuser, non-BYPASSRLS deployer. */
@Testcontainers
class SelectedSocietyMigrationIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();
    static final String DEPLOYER = "societix_selection_deployer";
    static final String SOCIETY = "44444444-4444-4444-4444-444444444444";
    static final String OTHER = "55555555-5555-5555-5555-555555555555";

    @Test
    void existingApprovedAndSuspendedMembersSelectTheirSocietyAndPendingOnesSelectNone() throws Exception {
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
            for (String society : new String[] {SOCIETY, OTHER}) {
                s.execute("INSERT INTO society(id, tenant_id, name, address, state) VALUES ('" + society + "', '" + society
                        + "', 'Existing " + society.charAt(0) + "', 'Test address', 'MH')");
            }
            String[] statuses = {"APPROVED", "PENDING", "SUSPENDED"};
            for (int i = 1; i <= 3; i++) {
                String identity = "00000000-0000-0000-000a-00000000000" + i;
                s.execute("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES ('" + identity
                        + "', 'uid-" + i + "', decode('00', 'hex'))");
                s.execute("INSERT INTO society_membership(id, tenant_id, identity_id, membership_type, status) VALUES ("
                        + "'00000000-0000-0000-000b-00000000000" + i + "', '" + SOCIETY + "', '" + identity
                        + "', 'RESIDENT', '" + statuses[i - 1] + "')");
            }
        }

        flyway(DEPLOYER, "deployer", "latest").migrate();

        try (Connection c = owner(); Statement s = c.createStatement()) {
            assertThat(scalar(s, "select selected_society_id::text from identity_account where firebase_uid = 'uid-1'"))
                    .isEqualTo(SOCIETY);
            assertThat(scalar(s, "select selected_society_id from identity_account where firebase_uid = 'uid-2'"))
                    .isNull();
            assertThat(scalar(s, "select selected_society_id::text from identity_account where firebase_uid = 'uid-3'"))
                    .isEqualTo(SOCIETY);
            // The same person may now hold a membership in a second society.
            s.execute("INSERT INTO society_membership(id, tenant_id, identity_id, membership_type, status) VALUES ("
                    + "'00000000-0000-0000-000c-000000000001', '" + OTHER + "', '00000000-0000-0000-000a-000000000001', "
                    + "'RESIDENT', 'PENDING')");
            assertThat(scalar(s, "select count(*) from society_membership "
                    + "where identity_id = '00000000-0000-0000-000a-000000000001'")).isEqualTo(2L);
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
