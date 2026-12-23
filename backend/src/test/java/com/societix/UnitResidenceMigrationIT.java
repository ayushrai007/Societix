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

/**
 * SOC-17: V27 must keep every existing occupancy and turn each owner's stay into dated ownership, under a
 * non-superuser, non-BYPASSRLS migration role. An owner whose stay overlapped no other owner's held the
 * whole unit; where owners' stays overlapped, the old records cannot say the split, so the share is
 * unknown (NULL) and no past or present date adds up to more than the whole.
 */
@Testcontainers
class UnitResidenceMigrationIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();
    static final String DEPLOYER = "societix_residence_deployer";
    static final String SOCIETY = "33333333-3333-3333-3333-333333333333";

    @Test
    void existingOccupanciesBecomeResidenceAndOwnershipWithoutLoss() throws Exception {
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
            for (int i = 1; i <= 7; i++) {
                s.execute("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES ('"
                        + id(i, 'a') + "', 'uid-" + i + "', decode('00', 'hex'))");
                s.execute("INSERT INTO society_membership(id, tenant_id, identity_id, membership_type, status) VALUES ('"
                        + id(i, 'b') + "', '" + SOCIETY + "', '" + id(i, 'a') + "', 'RESIDENT', 'APPROVED')");
            }
            s.execute("INSERT INTO society_unit(id, tenant_id, unit_label) VALUES ('" + id(1, 'c') + "', '" + SOCIETY
                    + "', 'A-101'), ('" + id(2, 'c') + "', '" + SOCIETY + "', 'A-102'), ('" + id(3, 'c') + "', '"
                    + SOCIETY + "', 'A-103'), ('" + id(4, 'c') + "', '" + SOCIETY + "', 'A-104')");
            // A-101: two co-owners living there now, and a past owner who moved out.
            occupancy(s, 1, 1, 1, "OWNER", "2026-01-10 10:00+05:30", null);
            occupancy(s, 2, 1, 2, "OWNER", "2026-02-02 00:30+05:30", null);
            occupancy(s, 3, 1, 3, "OWNER", "2025-05-01 09:00+05:30", "2025-12-31 20:00+05:30");
            // A-102: a tenant.
            occupancy(s, 4, 2, 4, "TENANT", "2026-03-15 08:00+05:30", null);
            // A-103: two former owners whose stays overlapped.
            occupancy(s, 5, 3, 5, "OWNER", "2024-01-01 09:00+05:30", "2024-06-30 18:00+05:30");
            occupancy(s, 6, 3, 6, "OWNER", "2024-03-01 09:00+05:30", "2024-12-31 18:00+05:30");
            // A-104: a former owner, then a current owner who moved in the day the first moved out.
            occupancy(s, 7, 4, 7, "OWNER", "2023-01-01 09:00+05:30", "2024-01-01 08:00+05:30");
            occupancy(s, 8, 4, 6, "OWNER", "2024-01-01 10:00+05:30", null);
        }

        flyway(DEPLOYER, "deployer", "latest").migrate();

        try (Connection c = owner(); Statement s = c.createStatement()) {
            assertThat(scalar(s, "select count(*) from unit_occupancy")).isEqualTo(8L);
            assertThat(scalar(s, "select string_agg(relationship, ',' order by id) from unit_occupancy"))
                    .isEqualTo("OWNER_RESIDENT,OWNER_RESIDENT,OWNER_RESIDENT,TENANT,"
                            + "OWNER_RESIDENT,OWNER_RESIDENT,OWNER_RESIDENT,OWNER_RESIDENT");
            assertThat(scalar(s, "select moved_in_on::text from unit_occupancy where id = '" + id(2, 'd') + "'"))
                    .as("00:30 on the 2nd in Kolkata is still the 1st in UTC; the move date is Kolkata's")
                    .isEqualTo("2026-02-02");
            assertThat(scalar(s, "select moved_out_on::text from unit_occupancy where id = '" + id(3, 'd') + "'"))
                    .isEqualTo("2025-12-31");
            assertThat(scalar(s, "select count(*) from unit_ownership")).isEqualTo(7L);
            assertThat(scalar(s, "select count(*) from unit_ownership where origin <> 'LEGACY_RESIDENCE'")).isEqualTo(0L);
            assertThat(scalar(s, "select count(*) from unit_ownership where unit_id = '" + id(1, 'c')
                    + "' and ends_on is null and share_basis_points is null"))
                    .as("the two current co-owners' split is unknown, not guessed").isEqualTo(2L);
            assertThat(scalar(s, "select share_basis_points from unit_ownership where membership_id = '" + id(3, 'b') + "'"))
                    .as("the past owner of A-101 overlapped nobody").isEqualTo(10000);
            assertThat(scalar(s, "select count(*) from unit_ownership where unit_id = '" + id(3, 'c')
                    + "' and share_basis_points is null"))
                    .as("former owners whose stays overlapped").isEqualTo(2L);
            assertThat(scalar(s, "select string_agg(coalesce(share_basis_points::text, '?'), ',' order by starts_on) "
                    + "from unit_ownership where unit_id = '" + id(4, 'c') + "'"))
                    .as("a stay that ends the day the next begins does not overlap it").isEqualTo("10000,10000");
            assertThat(scalar(s, "select count(*) from generate_series(date '2023-01-01', date '2026-12-31', interval '1 day') d "
                    + "where exists (select 1 from unit_ownership o where d::date >= o.starts_on "
                    + "and (o.ends_on is null or d::date < o.ends_on) group by o.unit_id "
                    + "having sum(o.share_basis_points) > 10000)"))
                    .as("no day's known shares add up to more than the whole").isEqualTo(0L);
            assertThat(scalar(s, "select starts_on::text || '..' || ends_on::text from unit_ownership "
                    + "where membership_id = '" + id(3, 'b') + "'")).isEqualTo("2025-05-01..2025-12-31");
            assertThat(scalar(s, "select count(*) from unit_ownership where membership_id = '" + id(4, 'b') + "'"))
                    .as("a tenant owns nothing").isEqualTo(0L);
            assertThat(scalar(s, "select relforcerowsecurity from pg_class where relname = 'unit_occupancy'"))
                    .isEqualTo(true);
            assertThat(scalar(s, "select relforcerowsecurity from pg_class where relname = 'unit_ownership'"))
                    .isEqualTo(true);
        }
    }

    private static void occupancy(Statement s, int row, int unit, int member, String relationship, String started,
            String ended) throws SQLException {
        s.execute("INSERT INTO unit_occupancy(id, tenant_id, unit_id, membership_id, relationship, started_at, ended_at) "
                + "VALUES ('" + id(row, 'd') + "', '" + SOCIETY + "', '" + id(unit, 'c') + "', '" + id(member, 'b')
                + "', '" + relationship + "', '" + started + "', " + (ended == null ? "NULL" : "'" + ended + "'") + ")");
    }

    private static String id(int n, char kind) {
        return "00000000-0000-0000-000" + kind + "-00000000000" + n;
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
