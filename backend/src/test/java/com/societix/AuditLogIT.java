package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.audit.AuditLogReader;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class AuditLogIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired AuditLogReader reader;
    @Autowired PostgreSQLContainer postgres;
    @Autowired MockMvc mvc;

    @Test
    void committedLedgerPostingAndPayoutChangesCreateAuditRows() {
        UUID tenant = society();
        UUID payout = UUID.randomUUID();
        UUID journal = UUID.randomUUID();
        inTenant(tenant, () -> {
            long period = jdbc.queryForObject("""
                    INSERT INTO accounting_period (tenant_id, starts_on, ends_on)
                    VALUES (?, '2026-01-01', '2026-12-31') RETURNING id
                    """, Long.class, tenant);
            jdbc.update("""
                    INSERT INTO ledger_transaction
                        (id, tenant_id, txn_date, description, source_type, source_ref,
                         idempotency_key, period_id, posted_by)
                    VALUES (?, ?, '2026-06-01', 'Test journal', 'TEST', 'test', 'test', ?, 'system')
                    """, journal, tenant, period);
            jdbc.update("""
                    INSERT INTO ledger_entry (tenant_id, txn_id, account_id, debit_minor, credit_minor)
                    SELECT tenant_id, ?, id, CASE WHEN code = '1000' THEN 100 ELSE 0 END,
                           CASE WHEN code = '5000' THEN 100 ELSE 0 END
                    FROM ledger_account WHERE tenant_id = ? AND code IN ('1000', '5000')
                    """, journal, tenant);
            jdbc.update("""
                    INSERT INTO vendor_payout (id, tenant_id, vendor_reference, payout_date,
                        base_amount_minor, gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key)
                    VALUES (?, ?, 'private vendor', '2026-06-01', 100, 0, 0, ?, 'test')
                    """, payout, tenant, UUID.randomUUID());
            return jdbc.update("""
                    UPDATE vendor_payout SET status = 'APPROVED', checker_id = ?, approved_at = now()
                    WHERE id = ?
                    """, UUID.randomUUID(), payout);
        });

        var rows = inTenant(tenant, () -> reader.page(tenant, 0));
        assertThat(rows).extracting(AuditLogReader.AuditEntry::action)
                .containsExactly("LEDGER_POSTED", "PAYOUT_REQUESTED", "PAYOUT_APPROVED");
        assertThat(rows).extracting(AuditLogReader.AuditEntry::operationId)
                .containsExactly(journal, payout, payout);
    }

    @Test
    void updateDeleteAndTruncateAreRejectedEvenForTheTableOwner() throws SQLException {
        UUID tenant = society();
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var sql = connection.createStatement()) {
            for (String mutation : List.of(
                    "UPDATE audit_log SET recorded_at = now()", "DELETE FROM audit_log", "TRUNCATE audit_log")) {
                assertThatThrownBy(() -> sql.execute(mutation))
                        .isInstanceOfSatisfying(SQLException.class, failure ->
                                assertThat(failure.getSQLState()).isEqualTo("23514"));
            }
        }
    }

    @Test
    void verifierDetectsTamperingAfterCheckingTheWholeChain() throws SQLException {
        UUID tenant = society();
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        var verification = inTenant(tenant, () -> reader.verify(tenant));
        assertThat(verification.valid()).isTrue();
        assertThat(verification.entryCount()).isEqualTo(2);
        assertThat(inTenant(tenant, () -> reader.page(tenant, 1))).singleElement()
                .extracting(AuditLogReader.AuditEntry::entryHash).isEqualTo(verification.headHash());

        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var sql = connection.createStatement()) {
            connection.setAutoCommit(false);
            sql.execute("ALTER TABLE audit_log DISABLE TRIGGER audit_log_immutable");
            try (var update = connection.prepareStatement("""
                    UPDATE audit_log SET operation_id = gen_random_uuid()
                    WHERE tenant_id = ? AND chain_position = 1
                    """)) {
                update.setObject(1, tenant);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            sql.execute("ALTER TABLE audit_log ENABLE TRIGGER audit_log_immutable");
            connection.commit();
        }
        var tampered = inTenant(tenant, () -> reader.verify(tenant));
        assertThat(tampered.valid()).isFalse();
        assertThat(tampered.firstInvalidPosition()).isEqualTo(1L);
    }

    @Test
    void tenantCannotReadOrAppendAnotherTenantsRows() {
        UUID tenant = society();
        UUID other = society();
        inTenant(other, () -> append(other, UUID.randomUUID()));
        assertThat(inTenant(tenant, () -> reader.page(other, 0))).isEmpty();
        assertThat(reader.page(other, 0)).isEmpty();
        var invalidTenantRows = transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', 'invalid', true)", String.class);
            return reader.page(other, 0);
        });
        assertThat(invalidTenantRows).isEmpty();
        assertThatThrownBy(() -> inTenant(tenant, () -> append(other, UUID.randomUUID())))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void deletionAuditSurvivesWithoutRetainingDeletedPersonalData(CapturedOutput output) {
        UUID tenant = society();
        UUID operation = UUID.randomUUID();
        String personalData = "visitor@example.invalid";
        inTenant(tenant, () -> {
            jdbc.execute("CREATE TEMP TABLE audit_privacy_fixture (contact TEXT) ON COMMIT DROP");
            jdbc.update("INSERT INTO audit_privacy_fixture VALUES (?)", personalData);
            assertThat(jdbc.update("DELETE FROM audit_privacy_fixture WHERE contact = ?", personalData)).isEqualTo(1);
            assertThat(jdbc.queryForList("SELECT contact FROM audit_privacy_fixture")).isEmpty();
            return append(tenant, operation);
        });

        assertThat(inTenant(tenant, () -> reader.page(tenant, 0))).singleElement().satisfies(entry -> {
            assertThat(entry.action()).isEqualTo("DATA_DELETED");
            assertThat(entry.operationId()).isEqualTo(operation);
            assertThat(entry.toString()).doesNotContain(personalData);
        });
        assertThat(output.getAll()).doesNotContain(personalData);
    }

    @Test
    void onlyAuditorsCanReadTheirSocietysLog() throws Exception {
        UUID tenant = society();
        UUID operation = UUID.randomUUID();
        inTenant(tenant, () -> append(tenant, operation));
        UUID other = society();
        inTenant(other, () -> append(other, UUID.randomUUID()));

        var auditor = member(tenant, "AUDITOR");
        mvc.perform(get("/api/v1/audit-log").with(auditor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].operationId").value(operation.toString()));
        mvc.perform(get("/api/v1/audit-log/verification").with(auditor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.entryCount").value(1));
        mvc.perform(get("/api/v1/audit-log").with(member(tenant, "RESIDENT")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/audit-log").param("after", "-1").with(auditor))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    private RequestPostProcessor member(UUID tenant, String role) {
        UUID identity = UUID.randomUUID();
        String uid = "soc40-" + identity;
        inTenant(tenant, () -> {
            jdbc.update("""
                    INSERT INTO identity_account (id, firebase_uid, phone_number_cipher)
                    VALUES (?, ?, decode('00', 'hex'))
                    """, identity, uid);
            return jdbc.update("""
                    INSERT INTO society_membership
                        (id, tenant_id, identity_id, membership_type, status, roles, authorization_version)
                    VALUES (?, ?, ?, 'RESIDENT', 'APPROVED', jsonb_build_array(?::text), 1)
                    """, UUID.randomUUID(), tenant, identity, role);
        });
        return jwt().jwt(token -> token.subject(uid)
                        .claim("userId", identity.toString()).claim("tenantId", tenant.toString())
                        .claim("authorizationVersion", 1).claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private UUID society() {
        UUID tenant = UUID.randomUUID();
        inTenant(tenant, () -> jdbc.update("""
                INSERT INTO society (id, tenant_id, name, address, state)
                VALUES (?, ?, 'Audit Society', 'Test address', 'MH')
                """, tenant, tenant));
        return tenant;
    }

    private int append(UUID tenant, UUID operation) {
        return jdbc.update("""
                INSERT INTO audit_log (tenant_id, action, operation_id) VALUES (?, 'DATA_DELETED', ?)
                """, tenant, operation);
    }

    private <T> T inTenant(UUID tenant, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return work.get();
        });
    }
}
