package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.treasury.domain.AccountingCalendar;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * SOC-100 part 2A, plan test 17 (AC-4): V17 upgrades and backfills a V12 database that already holds
 * societies, under a migration role that is neither a superuser nor {@code BYPASSRLS}.
 */
@Testcontainers
class AccountingPeriodMigrationRoleIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();

    private static final String DEPLOYER = "societix_period_deployer";
    private static final String PLAIN = "11111111-1111-1111-1111-111111111111";
    private static final String WITH_PERIODS = "22222222-2222-2222-2222-222222222222";

    @Test
    void deployRoleBackfillsExistingSocietiesAndLeavesTheirOwnPeriodsUntouched() throws Exception {
        String database = databaseAtV12("period_backfill");
        execute(database, insertSociety(PLAIN));
        execute(database, insertSociety(WITH_PERIODS));
        execute(database, "INSERT INTO accounting_period(tenant_id, starts_on, ends_on, status) VALUES "
                + "('" + WITH_PERIODS + "', '2024-04-01', '2024-09-30', 'CLOSED'), "
                + "('" + WITH_PERIODS + "', '2024-10-01', '2025-03-31', 'OPEN')");
        String before = scalar(database, periodRows()).toString();

        assertThat(deployerMigration(database).migrate().success).isTrue();

        assertThat(scalar(database, "SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = '" + DEPLOYER + "'"))
                .isEqualTo(false);
        LocalDate year = AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC()));
        assertThat(scalar(database, "SELECT count(*) || ' ' || min(starts_on) || ' ' || max(ends_on) || ' ' "
                        + "|| string_agg(DISTINCT origin || status, ',') FROM accounting_period WHERE tenant_id = '" + PLAIN + "'"))
                .isEqualTo("12 " + year + " " + year.plusYears(1).minusDays(1) + " GENERATEDOPEN");
        assertThat(policies(database, PLAIN)).isEqualTo(year + " MONTHLY");

        assertThat(scalar(database, periodRows())).hasToString(before);
        assertThat(policies(database, WITH_PERIODS)).isEqualTo("2024-04-01 MANUAL");
        assertThat(scalar(database, "SELECT string_agg(DISTINCT origin, ',') FROM accounting_period "
                        + "WHERE tenant_id = '" + WITH_PERIODS + "'"))
                .isEqualTo("MANUAL");
        assertThat(scalar(database, "SELECT count(*) FROM accounting_financial_year WHERE tenant_id = '" + WITH_PERIODS + "'"))
                .isEqualTo(1L);

        // Only the narrow, documented society(id) grant survives the backfill.
        assertThat(scalar(database, "SELECT to_regprocedure('backfill_accounting_periods()') IS NULL "
                        + "AND NOT has_table_privilege('societix_outbox_queue_reader', 'accounting_period', 'SELECT, INSERT') "
                        + "AND NOT has_table_privilege('societix_outbox_queue_reader', 'accounting_financial_year', 'SELECT, INSERT, UPDATE') "
                        + "AND NOT has_table_privilege('societix_outbox_queue_reader', 'outbox', 'INSERT') "
                        + "AND has_column_privilege('societix_outbox_queue_reader', 'society', 'id', 'SELECT')"))
                .isEqualTo(true);

        // Running the upgrade and the shared generation function again changes nothing.
        assertThat(deployerMigration(database).migrate().migrationsExecuted).isZero();
        for (String society : new String[] {PLAIN, WITH_PERIODS}) {
            assertThat(scalar(database, "SELECT ensure_accounting_periods('" + society + "', DATE '" + year + "')"))
                    .isEqualTo(0);
        }
    }

    @Test
    void upgradeStopsWithAClearMessageInsteadOfRewritingInvalidRows() throws Exception {
        String overlapping = databaseAtV12("period_overlap");
        execute(overlapping, insertSociety(PLAIN));
        execute(overlapping, "INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES "
                + "('" + PLAIN + "', '2026-04-01', '2026-06-30'), ('" + PLAIN + "', '2026-06-30', '2026-07-31')");
        assertThatThrownBy(() -> deployerMigration(overlapping).migrate()).hasMessageContaining("overlapping accounting_period rows");

        String crossing = databaseAtV12("period_crossing");
        execute(crossing, insertSociety(PLAIN));
        execute(crossing, "INSERT INTO accounting_period(tenant_id, starts_on, ends_on) VALUES "
                + "('" + PLAIN + "', '2026-01-01', '2026-12-31')");
        assertThatThrownBy(() -> deployerMigration(crossing).migrate()).hasMessageContaining("cross 31 March");
    }

    /** A database migrated to V12 by the owner and then handed to the restricted deploy role. */
    private static String databaseAtV12(String name) throws SQLException {
        execute(POSTGRES.getDatabaseName(), "CREATE DATABASE " + name);
        flyway(name, POSTGRES.getUsername(), POSTGRES.getPassword(), "12").migrate();
        // An administrator provisions pgvector before V50, as in every environment (SOC-180).
        execute(name, "CREATE EXTENSION IF NOT EXISTS vector");
        execute(name, "DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + DEPLOYER + "') THEN "
                + "CREATE ROLE " + DEPLOYER + " LOGIN PASSWORD 'deployer' NOSUPERUSER NOBYPASSRLS; "
                + "GRANT societix_outbox_queue_reader TO " + DEPLOYER + "; END IF; END $$");
        execute(name, "ALTER DATABASE " + name + " OWNER TO " + DEPLOYER);
        execute(name, """
                DO $$ DECLARE r record; BEGIN
                  FOR r IN SELECT c.oid::regclass AS n, c.relkind FROM pg_class c
                           WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p') LOOP
                    EXECUTE format('ALTER TABLE %%s OWNER TO %1$s', r.n);
                  END LOOP;
                  FOR r IN SELECT p.oid::regprocedure AS n FROM pg_proc p
                           WHERE p.pronamespace = 'public'::regnamespace AND p.proowner = current_user::regrole LOOP
                    EXECUTE format('ALTER FUNCTION %%s OWNER TO %1$s', r.n);
                  END LOOP;
                END $$
                """.formatted(DEPLOYER));
        return name;
    }

    private static Flyway deployerMigration(String database) {
        return flyway(database, DEPLOYER, "deployer", "latest");
    }

    private static Flyway flyway(String database, String user, String password, String target) {
        return Flyway.configure().dataSource(url(database), user, password)
                .placeholders(Map.of("app_runtime_role", TestcontainersConfiguration.APP_RUNTIME_ROLE))
                .target(target).load();
    }

    private static String insertSociety(String id) {
        return "INSERT INTO society(id, tenant_id, name, address, state) VALUES ('" + id + "', '" + id
                + "', 'Existing', 'Test address', 'MH')";
    }

    private static String periodRows() {
        return "SELECT string_agg(id || ':' || starts_on || ':' || ends_on || ':' || status, ',' ORDER BY id) "
                + "FROM accounting_period WHERE tenant_id = '" + WITH_PERIODS + "'";
    }

    private static Object policies(String database, String society) throws SQLException {
        return scalar(database, "SELECT string_agg(effective_from || ' ' || mode, ',') "
                + "FROM accounting_period_policy WHERE tenant_id = '" + society + "'");
    }

    private static String url(String database) {
        return POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + database);
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection connection = owner(database); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Object scalar(String database, String sql) throws SQLException {
        try (Connection connection = owner(database);
                Statement statement = connection.createStatement();
                var result = statement.executeQuery(sql)) {
            assertThat(result.next()).isTrue();
            return result.getObject(1);
        }
    }

    private static Connection owner(String database) throws SQLException {
        return DriverManager.getConnection(url(database), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
