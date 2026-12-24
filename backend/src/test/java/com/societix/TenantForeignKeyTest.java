package com.societix;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * SOC-44: a foreign key between two tenant tables must include {@code tenant_id} on both sides.
 *
 * <p>Row-level security stops tenant A from reading tenant B's rows, but not a single-column key that
 * links them. This test reads every foreign key from {@code pg_constraint} after all migrations and
 * fails on one that leaves {@code tenant_id} out.
 *
 * <ul>
 *   <li>"a test fails when a tenant table references another tenant table without tenant_id in the key"
 *       — {@link #everyForeignKeyBetweenTenantTablesIncludesTenantId()} and
 *       {@link #theCheckCatchesASingleColumnKey()}</li>
 *   <li>"the allow-list names only global tables" — {@link #theAllowListNamesOnlyGlobalTables()}</li>
 *   <li>"existing violations on master are listed and fixed or allow-listed" — the first test passes on
 *       master with an empty list of exceptions</li>
 * </ul>
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TenantForeignKeyTest {

    /**
     * Tables shared by every society. A key that points at one of them needs no {@code tenant_id}: the
     * referenced row belongs to no single society (an identity), or is the society itself.
     */
    static final Map<String, String> GLOBAL_TABLES = Map.of(
            "identity_account", "one person's sign-in identity, shared by all their memberships",
            "society", "the tenant itself; tenant tables point at it through their own tenant_id");

    /**
     * Every foreign key whose two tables both hold a tenant_id column, with its key columns. A table is a
     * tenant table because it has tenant_id, whether or not row-level security is enabled on it yet, so a
     * new table that also forgot its policy is still checked.
     */
    private static final String TENANT_FOREIGN_KEYS = """
            SELECT c.conname AS name,
                   src.relname AS source_table,
                   dst.relname AS target_table,
                   (SELECT array_agg(a.attname::text ORDER BY k.ord) FROM unnest(c.conkey) WITH ORDINALITY k(attnum, ord)
                        JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum) AS source_columns,
                   (SELECT array_agg(a.attname::text ORDER BY k.ord) FROM unnest(c.confkey) WITH ORDINALITY k(attnum, ord)
                        JOIN pg_attribute a ON a.attrelid = c.confrelid AND a.attnum = k.attnum) AS target_columns
            FROM pg_constraint c
            JOIN pg_class src ON src.oid = c.conrelid
            JOIN pg_class dst ON dst.oid = c.confrelid
            JOIN pg_namespace n ON n.oid = src.relnamespace
            WHERE c.contype = 'f'
              AND n.nspname = 'public'
              AND EXISTS (SELECT 1 FROM pg_attribute a
                          WHERE a.attrelid = src.oid AND a.attname = 'tenant_id' AND NOT a.attisdropped)
              AND EXISTS (SELECT 1 FROM pg_attribute a
                          WHERE a.attrelid = dst.oid AND a.attname = 'tenant_id' AND NOT a.attisdropped)
            ORDER BY 1
            """;

    private final JdbcTemplate jdbc;

    @Autowired
    TenantForeignKeyTest(Flyway flyway) {
        // Read the catalogue as the owner role Flyway migrates with.
        this.jdbc = new JdbcTemplate(flyway.getConfiguration().getDataSource());
    }

    @Test
    void everyForeignKeyBetweenTenantTablesIncludesTenantId() {
        List<String> violations = jdbc.query(TENANT_FOREIGN_KEYS, (row, number) -> {
                    String target = row.getString("target_table");
                    List<String> from = List.of((String[]) row.getArray("source_columns").getArray());
                    List<String> to = List.of((String[]) row.getArray("target_columns").getArray());
                    boolean ok = GLOBAL_TABLES.containsKey(target)
                            || (from.contains("tenant_id") && to.contains("tenant_id")
                                    && from.indexOf("tenant_id") == to.indexOf("tenant_id"));
                    return ok ? null : row.getString("source_table") + "." + row.getString("name") + " " + from
                            + " -> " + target + " " + to;
                })
                .stream()
                .filter(Objects::nonNull)
                .toList();

        // The query must see the existing tenant keys, or an empty result would prove nothing.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM (" + TENANT_FOREIGN_KEYS + ") keys", Integer.class))
                .isGreaterThan(5);
        assertThat(violations)
                .as("foreign keys between tenant tables must include tenant_id on both sides "
                        + "(docs/database-migrations.md, SOC-44)")
                .isEmpty();
    }

    @Test
    void theCheckCatchesASingleColumnKey() {
        // A deliberately wrong pair of tenant tables, created and rolled back on one connection.
        List<String> found = jdbc.execute((ConnectionCallback<List<String>>) connection -> {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE soc44_parent (id uuid PRIMARY KEY, tenant_id uuid NOT NULL)");
                statement.execute("CREATE TABLE soc44_child (id uuid PRIMARY KEY, tenant_id uuid NOT NULL, "
                        + "parent_id uuid REFERENCES soc44_parent(id))");
                statement.execute("ALTER TABLE soc44_child ENABLE ROW LEVEL SECURITY");
                List<String> tables = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery("SELECT source_table FROM (" + TENANT_FOREIGN_KEYS
                        + ") keys WHERE NOT ('tenant_id' = ANY (source_columns)) AND target_table = 'soc44_parent'")) {
                    while (rows.next()) {
                        tables.add(rows.getString(1));
                    }
                }
                return tables;
            } finally {
                connection.rollback();
                connection.setAutoCommit(autoCommit);
            }
        });
        assertThat(found).containsExactly("soc44_child");
    }

    @Test
    void theCheckCatchesASingleColumnKeyOnATableWithoutRowLevelSecurity() {
        // A new tenant table that forgot both its RLS policy and tenant_id in its key is still found.
        List<String> found = jdbc.execute((ConnectionCallback<List<String>>) connection -> {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE soc44_norls_parent (id uuid PRIMARY KEY, tenant_id uuid NOT NULL)");
                statement.execute("CREATE TABLE soc44_norls_child (id uuid PRIMARY KEY, tenant_id uuid NOT NULL, "
                        + "parent_id uuid REFERENCES soc44_norls_parent(id))");
                List<String> tables = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery("SELECT source_table FROM (" + TENANT_FOREIGN_KEYS
                        + ") keys WHERE NOT ('tenant_id' = ANY (source_columns)) "
                        + "AND target_table = 'soc44_norls_parent'")) {
                    while (rows.next()) {
                        tables.add(rows.getString(1));
                    }
                }
                return tables;
            } finally {
                connection.rollback();
                connection.setAutoCommit(autoCommit);
            }
        });
        assertThat(found).containsExactly("soc44_norls_child");
    }

    @Test
    void theAllowListNamesOnlyGlobalTables() {
        // A global table has no tenant_id column of its own, or is the tenant table itself.
        Set<String> withTenantColumn = Set.copyOf(jdbc.queryForList("""
                SELECT c.relname FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
                WHERE a.attname = 'tenant_id' AND NOT a.attisdropped AND c.relname = ANY (?)
                """, String.class, (Object) GLOBAL_TABLES.keySet().toArray(String[]::new)));
        assertThat(withTenantColumn).isSubsetOf(Set.of("society"));
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM information_schema.columns WHERE table_name = 'society' "
                                + "AND column_name = 'id'",
                        Integer.class))
                .isEqualTo(1);
    }
}
