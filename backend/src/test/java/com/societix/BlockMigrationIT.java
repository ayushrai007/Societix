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

/** SOC-18: V28 turns each typed wing into a block and links its units, under a non-superuser deployer. */
@Testcontainers
class BlockMigrationIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();
    static final String DEPLOYER = "societix_block_deployer";
    static final String SOCIETY = "55555555-5555-5555-5555-555555555555";

    @Test
    void typedWingsBecomeBlocksAndUnitsKeepTheirLabels() throws Exception {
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
            s.execute("INSERT INTO society_unit(id, tenant_id, unit_label, wing) VALUES "
                    + "(gen_random_uuid(), '" + SOCIETY + "', 'A-101', 'East'), "
                    + "(gen_random_uuid(), '" + SOCIETY + "', 'A-102', ' East '), "
                    + "(gen_random_uuid(), '" + SOCIETY + "', 'B-101', 'West'), "
                    + "(gen_random_uuid(), '" + SOCIETY + "', 'V-1', NULL)");
            // A pending application for a new flat in the East wing.
            s.execute("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES "
                    + "('66666666-6666-6666-6666-666666666666', 'block-migration-applicant', '\\x00')");
            s.execute("INSERT INTO society_membership(id, tenant_id, identity_id, membership_type) VALUES "
                    + "('77777777-7777-7777-7777-777777777777', '" + SOCIETY + "', "
                    + "'66666666-6666-6666-6666-666666666666', 'RESIDENT')");
            s.execute("INSERT INTO unit_application(id, tenant_id, membership_id, proposed_unit_label, proposed_wing, "
                    + "relationship) VALUES (gen_random_uuid(), '" + SOCIETY + "', "
                    + "'77777777-7777-7777-7777-777777777777', 'A-103', ' East ', 'OWNER')");
        }

        flyway(DEPLOYER, "deployer", "latest").migrate();

        try (Connection c = owner(); Statement s = c.createStatement()) {
            assertThat(scalar(s, "select string_agg(name || ':' || kind, ',' order by sort_order) from society_block"))
                    .isEqualTo("East:WING,West:WING");
            assertThat(scalar(s, "select count(*) from society_unit su join society_block b on b.id = su.block_id "
                    + "where b.name = 'East'")).isEqualTo(2L);
            assertThat(scalar(s, "select count(*) from society_unit where block_id is null")).isEqualTo(1L);
            assertThat(scalar(s, "select count(*) from society_unit")).isEqualTo(4L);
            assertThat(scalar(s, "select coalesce(b.name, 'no block') from unit_application ua "
                    + "left join society_block b on b.id = ua.proposed_block_id where ua.proposed_unit_label = 'A-103'"))
                    .as("the pending application keeps the East block, though forced RLS hides it from the deployer")
                    .isEqualTo("East");
            assertThat(scalar(s, "select relforcerowsecurity from pg_class where relname = 'unit_application'"))
                    .isEqualTo(true);
            assertThat(scalar(s, "select relforcerowsecurity from pg_class where relname = 'society_unit'"))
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
