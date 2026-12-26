package com.societix;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Verifies the V55-to-V69 upgrade and the previous backend's SQL as the runtime role. */
@Testcontainers
class TicketRolloutCompatibilityIT {
    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();

    @Test
    void previousBackendCanReadAndWriteTicketsBeforeAndAfterTheUpgrade() throws Exception {
        migrate("55");
        var owner = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        UUID society = UUID.randomUUID();
        UUID member = createSociety(owner, society);
        UUID existing = UUID.randomUUID();
        insertLegacyTicket(owner, society, member, existing);

        migrate("latest");
        UUID newSociety = UUID.randomUUID();
        UUID newMember = createSociety(owner, newSociety);
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            connection.setAutoCommit(false);
            var runtime = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            runtime.execute("SET LOCAL ROLE " + TestcontainersConfiguration.APP_RUNTIME_ROLE);
            runtime.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            assertThat(runtime.queryForMap("""
                    SELECT category, reference, workflow_status, version FROM ticket WHERE id = ?
                    """, existing)).containsEntry("category", "MAINTENANCE").containsEntry("reference", "T-2026-000001")
                    .containsEntry("workflow_status", "OPEN").containsEntry("version", 0L);

            runtime.update("UPDATE ticket_category SET name = 'Repairs' WHERE legacy_code = 'MAINTENANCE'");
            UUID legacy = UUID.randomUUID();
            insertLegacyTicket(runtime, society, member, legacy);
            assertThat(runtime.queryForMap("""
                    SELECT ticket.reference, category.name FROM ticket JOIN ticket_category category
                     ON category.tenant_id = ticket.tenant_id AND category.id = ticket.category_id WHERE ticket.id = ?
                    """, legacy)).containsEntry("reference", "T-2026-000002").containsEntry("name", "Repairs");
            runtime.update("UPDATE ticket SET assignee_membership_id = ?, updated_at = now() WHERE id = ?", member, legacy);
            runtime.update("UPDATE ticket SET status = 'IN_PROGRESS', updated_at = now() WHERE id = ?", legacy);
            runtime.update("""
                    INSERT INTO ticket_event(tenant_id, ticket_id, action, actor_membership_id, from_status, to_status, acted_at)
                    VALUES (?, ?, 'STATUS_CHANGED', ?, 'OPEN', 'IN_PROGRESS', now())
                    """, society, legacy, member);
            assertThat(runtime.queryForMap("SELECT workflow_status, version FROM ticket WHERE id = ?", legacy))
                    .containsEntry("workflow_status", "IN_PROGRESS").containsEntry("version", 2L);
            assertThat(runtime.queryForObject("SELECT workflow_action FROM ticket_event WHERE ticket_id = ?",
                    String.class, legacy)).isNull();

            runtime.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, newSociety.toString());
            UUID first = UUID.randomUUID();
            insertLegacyTicket(runtime, newSociety, newMember, first);
            assertThat(runtime.queryForObject("SELECT reference FROM ticket WHERE id = ?", String.class, first))
                    .isEqualTo("T-2026-000001");
            assertThat(runtime.queryForObject("SELECT count(*) FROM ticket WHERE id = ?", Long.class, legacy)).isZero();
            connection.commit();
        }
        assertThat(owner.queryForObject("SELECT count(*) FROM pg_class WHERE relname IN ('society', 'ticket')"
                + " AND relrowsecurity AND relforcerowsecurity", Long.class)).isEqualTo(2L);
    }

    private static UUID createSociety(JdbcTemplate owner, UUID society) {
        UUID identity = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        owner.update("INSERT INTO society(id, tenant_id, name, address, state) VALUES (?, ?, 'Test', 'Road', 'MH')",
                society, society);
        owner.update("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                identity, "ticket-rollout-" + identity, new byte[] {1});
        owner.update("""
                INSERT INTO society_membership(id, tenant_id, identity_id, membership_type, status, display_name)
                VALUES (?, ?, ?, 'RESIDENT', 'APPROVED', 'Reporter')
                """, membership, society, identity);
        return membership;
    }

    private static void insertLegacyTicket(JdbcTemplate jdbc, UUID society, UUID member, UUID ticket) {
        jdbc.update("""
                INSERT INTO ticket(id, tenant_id, title, description, category, status, raised_by_membership_id,
                                   created_at, updated_at)
                VALUES (?, ?, 'Water leak', 'Please repair', 'MAINTENANCE', 'OPEN', ?,
                        '2025-12-31T20:00:00Z', '2025-12-31T20:00:00Z')
                """, ticket, society, member);
    }

    private static void migrate(String target) {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .placeholders(Map.of("app_runtime_role", TestcontainersConfiguration.APP_RUNTIME_ROLE))
                .target(target).load().migrate();
    }
}
