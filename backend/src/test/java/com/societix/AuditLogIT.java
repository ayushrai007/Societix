package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.audit.AuditLog;
import com.societix.privacy.AuditConsumerFixture;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class AuditLogIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired AuditLog reader;
    @Autowired PostgreSQLContainer postgres;
    @Autowired MockMvc mvc;

    @Test
    void committedLedgerPostingAndPayoutChangesCreateAuditRows() {
        UUID tenant = UUID.randomUUID();
        inTenant(tenant, () -> jdbc.update("""
                INSERT INTO society (id, tenant_id, name, address, state, onboarding_period_mode)
                VALUES (?, ?, 'Audit Society', 'Test address', 'MH', 'MANUAL')
                """, tenant, tenant));
        UUID payout = UUID.randomUUID();
        UUID journal = UUID.randomUUID();
        inTenant(tenant, () -> {
            long period = jdbc.queryForObject("""
                    INSERT INTO accounting_period (tenant_id, starts_on, ends_on)
                    VALUES (?, '2026-04-01', '2027-03-31') RETURNING id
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
            UUID vendor = VendorTestData.vendorWithBankAccount(jdbc, tenant, "private vendor");
            jdbc.update("""
                    INSERT INTO vendor_payout (id, tenant_id, vendor_id, vendor_reference, payout_date,
                        base_amount_minor, gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key)
                    VALUES (?, ?, ?, 'private vendor', '2026-06-01', 100, 0, 0, ?, 'test')
                    """, payout, tenant, vendor, UUID.randomUUID());
            // As the upgraded app does (SOC-112 rollout boundary).
            jdbc.queryForObject("SELECT set_config('societix.payout_writer', 'v23', true)", String.class);
            return jdbc.update("""
                    UPDATE vendor_payout SET status = 'APPROVED', checker_id = ?, approved_at = now(),
                        vendor_bank_revision_id = (SELECT id FROM vendor_bank_revision WHERE vendor_id = ?)
                    WHERE id = ?
                    """, UUID.randomUUID(), vendor, payout);
        });

        var rows = inTenant(tenant, () -> reader.page(tenant, 0, 100));
        assertThat(rows).extracting(AuditLog.Entry::action)
                .containsExactly("LEDGER_POSTED", "VENDOR_BANK_REVISION_PROPOSED", "PAYOUT_REQUESTED",
                        "PAYOUT_APPROVED");
        assertThat(rows).extracting(AuditLog.Entry::operationId)
                .containsExactly(journal, bankRevision(tenant), payout, payout);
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
        var checkpoint = inTenant(tenant, () -> reader.checkpoint(tenant)).orElseThrow();
        var verification = inTenant(tenant, () -> reader.verify(tenant, checkpoint));
        assertThat(verification.valid()).isTrue();
        assertThat(verification.entryCount()).isEqualTo(2);
        assertThat(inTenant(tenant, () -> reader.page(tenant, 1, 100))).singleElement()
                .extracting(AuditLog.Entry::entryHash).isEqualTo(verification.headHash());

        tamper(tenant, "UPDATE audit_log SET operation_id = gen_random_uuid() "
                + "WHERE tenant_id = ? AND chain_position = 1");
        var tampered = inTenant(tenant, () -> reader.verify(tenant, checkpoint));
        assertThat(tampered.valid()).isFalse();
        assertThat(tampered.firstInvalidPosition()).isEqualTo(1L);
    }

    /** Who acted and which record an entry names are in the hash, so changing either breaks the chain. */
    @Test
    void changingAnEntrysActorOrRecordBreaksTheChain() throws SQLException {
        for (String mutation : List.of(
                "UPDATE audit_log SET actor_membership_id = gen_random_uuid() WHERE tenant_id = ?",
                "UPDATE audit_log SET resource_id = gen_random_uuid() WHERE tenant_id = ?",
                "UPDATE audit_log SET resource_type = 'ledger_transaction' WHERE tenant_id = ?",
                "UPDATE audit_log SET resource_type = NULL, resource_id = NULL WHERE tenant_id = ?",
                "UPDATE audit_log SET hash_version = 1 WHERE tenant_id = ?")) {
            UUID tenant = society();
            UUID record = UUID.randomUUID();
            inTenant(tenant, () -> jdbc.update(
                    "INSERT INTO audit_log (tenant_id, action, operation_id, resource_type, resource_id) "
                            + "VALUES (?, 'DATA_DELETED', ?, 'vendor_payout', ?)",
                    tenant, UUID.randomUUID(), record));
            var checkpoint = inTenant(tenant, () -> reader.checkpoint(tenant)).orElseThrow();
            assertThat(inTenant(tenant, () -> reader.verify(tenant, checkpoint)).valid()).isTrue();

            tamper(tenant, mutation);
            var tampered = inTenant(tenant, () -> reader.verify(tenant, checkpoint));
            assertThat(tampered.valid()).as(mutation).isFalse();
            assertThat(tampered.firstInvalidPosition()).as(mutation).isEqualTo(1L);
        }
    }

    @Test
    void replacingTheDatabaseHashFunctionCannotHideTampering() throws SQLException {
        UUID tenant = society();
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        var checkpoint = inTenant(tenant, () -> reader.checkpoint(tenant)).orElseThrow();

        try (var owner = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var sql = owner.createStatement()) {
            String original;
            try (var result = sql.executeQuery(
                    "SELECT pg_get_functiondef('audit_entry_hash_v2(bytea,uuid,bigint,uuid,timestamptz,text,uuid,text,uuid)'::regprocedure)")) {
                assertThat(result.next()).isTrue();
                original = result.getString(1);
            }
            try {
                tamper(tenant, "UPDATE audit_log SET operation_id = gen_random_uuid() WHERE tenant_id = ?");
                sql.execute("""
                        CREATE OR REPLACE FUNCTION audit_entry_hash_v2(previous_hash bytea, tenant_id uuid,
                            chain_position bigint, operation_id uuid, recorded_at timestamptz, action text,
                            actor_membership_id uuid, resource_type text, resource_id uuid)
                        RETURNS bytea LANGUAGE sql AS $$
                            SELECT entry_hash FROM public.audit_log
                            WHERE audit_log.tenant_id = $2 AND audit_log.chain_position = $3
                        $$;
                        """);
                var verification = inTenant(tenant, () -> reader.verify(tenant, checkpoint));
                assertThat(verification.checkpointMatches()).isTrue();
                assertThat(verification.valid()).isFalse();
                assertThat(verification.firstInvalidPosition()).isEqualTo(1L);
            } finally {
                sql.execute(original);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"chain_position = 3", "TRUE", "chain_position = 2"})
    void checkpointDetectsTailRemovalTotalRemovalAndMiddleRemoval(String predicate) throws Exception {
        UUID tenant = society();
        for (int index = 0; index < 3; index++) {
            inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        }
        var checkpoint = inTenant(tenant, () -> reader.checkpoint(tenant)).orElseThrow();
        tamper(tenant, "DELETE FROM audit_log WHERE tenant_id = ? AND " + predicate);
        assertThat(inTenant(tenant, () -> reader.verify(tenant, checkpoint)).valid()).isFalse();
    }

    @Test
    void verifierRejectsReorderedEntries() throws Exception {
        UUID tenant = society();
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        var checkpoint = inTenant(tenant, () -> reader.checkpoint(tenant)).orElseThrow();
        tamper(tenant,
                "UPDATE audit_log SET chain_position = chain_position + 10 WHERE tenant_id = ?",
                "UPDATE audit_log SET chain_position = 13 - chain_position WHERE tenant_id = ?");
        var verification = inTenant(tenant, () -> reader.verify(tenant, checkpoint));
        assertThat(verification.valid()).isFalse();
        assertThat(verification.firstInvalidPosition()).isEqualTo(1L);
    }

    @Test
    void trustedCheckpointAcceptsAnExtensionAndRejectsAnIncorrectHash() {
        UUID tenant = society();
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        var checkpoint = inTenant(tenant, () -> reader.checkpoint(tenant)).orElseThrow();
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));

        var verification = inTenant(tenant, () -> reader.verify(tenant, checkpoint));
        assertThat(verification.valid()).isTrue();
        assertThat(verification.checkpointMatches()).isTrue();
        assertThat(verification.entryCount()).isEqualTo(2);
        var wrongHash = new AuditLog.Checkpoint(tenant, checkpoint.position(), "00".repeat(32));
        assertThat(inTenant(tenant, () -> reader.verify(tenant, wrongHash)).valid()).isFalse();
    }

    @Test
    void runtimeRoleCannotMutateAuditRows() {
        UUID tenant = society();
        inTenant(tenant, () -> append(tenant, UUID.randomUUID()));
        for (String mutation : List.of(
                "UPDATE audit_log SET recorded_at = now()", "DELETE FROM audit_log", "TRUNCATE audit_log")) {
            assertThatThrownBy(() -> inTenant(tenant, () -> jdbc.update(mutation)))
                    .isInstanceOfSatisfying(DataAccessException.class, failure ->
                            assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(
                                    SQLException.class, sql -> assertThat(sql.getSQLState()).isEqualTo("42501")));
        }
    }

    @Test
    void concurrentFirstAppendsBuildOneChainWithoutBlockingAnotherSociety() throws Exception {
        UUID tenant = society();
        UUID other = society();
        var firstWritten = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> inTenant(tenant, () -> {
                reader.append(tenant, AuditLog.Action.DATA_DELETED, UUID.randomUUID());
                firstWritten.countDown();
                await(releaseFirst);
                return null;
            }));
            try {
                await(firstWritten);
                var secondReady = new CountDownLatch(1);
                var second = workers.submit(() -> inTenant(tenant, () -> {
                    secondReady.countDown();
                    return append(tenant, UUID.randomUUID());
                }));
                await(secondReady);
                assertThatThrownBy(() -> second.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                var independent = workers.submit(() -> inTenant(other, () -> append(other, UUID.randomUUID())));
                assertThat(independent.get(5, TimeUnit.SECONDS)).isEqualTo(1);
                releaseFirst.countDown();
                first.get(5, TimeUnit.SECONDS);
                assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(1);
            } finally {
                releaseFirst.countDown();
            }
        }
        var checkpoint = inTenant(tenant, () -> reader.checkpoint(tenant)).orElseThrow();
        assertThat(checkpoint.position()).isEqualTo(2);
        assertThat(inTenant(tenant, () -> reader.verify(tenant, checkpoint)).valid()).isTrue();
        assertThat(inTenant(other, () -> reader.checkpoint(other)).orElseThrow().position()).isEqualTo(1);
    }

    @Test
    void externalConsumerBusinessWriteRollsBackWithAuditAndCanRetry() {
        UUID tenant = UUID.randomUUID();
        UUID operation = UUID.randomUUID();
        var consumer = new AuditConsumerFixture(reader);
        Runnable write = () -> insertSociety(tenant);

        assertThatThrownBy(() -> reader.append(tenant, AuditLog.Action.DATA_DELETED, operation))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> inTenant(tenant, () -> {
            consumer.recordDeletion(tenant, operation, write);
            throw new IllegalStateException("Business transaction failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(inTenant(tenant, () -> jdbc.queryForObject("SELECT count(*) FROM society", Integer.class)))
                .isZero();
        assertThat(inTenant(tenant, () -> reader.checkpoint(tenant))).isEmpty();

        inTenant(tenant, () -> {
            consumer.recordDeletion(tenant, operation, write);
            reader.append(tenant, AuditLog.Action.DATA_DELETED, operation);
            return null;
        });
        assertThat(inTenant(tenant, () -> jdbc.queryForObject("SELECT count(*) FROM society", Integer.class)))
                .isEqualTo(1);
        assertThat(inTenant(tenant, () -> reader.page(tenant, 0, 100))).singleElement()
                .extracting(AuditLog.Entry::operationId).isEqualTo(operation);
    }

    @Test
    void tenantCannotReadOrAppendAnotherTenantsRows() {
        UUID tenant = society();
        UUID other = society();
        inTenant(other, () -> append(other, UUID.randomUUID()));
        assertThat(inTenant(tenant, () -> jdbc.queryForList("SELECT * FROM audit_log"))).isEmpty();
        assertThat(jdbc.queryForList("SELECT * FROM audit_log")).isEmpty();
        var invalidTenantRows = transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', 'invalid', true)", String.class);
            return jdbc.queryForList("SELECT * FROM audit_log");
        });
        assertThat(invalidTenantRows).isEmpty();
        var otherCheckpoint = inTenant(other, () -> reader.checkpoint(other)).orElseThrow();
        assertThatThrownBy(() -> inTenant(tenant, () -> reader.verify(tenant, otherCheckpoint)))
                .isInstanceOf(AccessDeniedException.class);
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

        assertThat(inTenant(tenant, () -> reader.page(tenant, 0, 100))).singleElement().satisfies(entry -> {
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
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].operationId").value(operation.toString()))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
        var checkpoint = mvc.perform(get("/api/v1/audit-log/checkpoint").with(auditor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(tenant.toString()))
                .andReturn().getResponse().getContentAsString();
        mvc.perform(post("/api/v1/audit-log/verification").with(auditor)
                        .contentType("application/json").content(checkpoint))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.entryCount").value(1));
        mvc.perform(post("/api/v1/audit-log/verification").with(auditor).contentType("application/json")
                        .content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/audit-log").with(member(tenant, "RESIDENT")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/audit-log").param("cursor", "not-a-cursor").with(auditor))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                .andExpect(jsonPath("$.traceId").isNotEmpty())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    void checkpointEndpointReturns204ForEmptyChainAndRejectsAnotherSocietysCheckpoint() throws Exception {
        UUID tenant = society();
        UUID other = society();
        var auditor = member(tenant, "AUDITOR");
        mvc.perform(get("/api/v1/audit-log/checkpoint").with(auditor)).andExpect(status().isNoContent());
        inTenant(other, () -> append(other, UUID.randomUUID()));
        var otherCheckpoint = mvc.perform(get("/api/v1/audit-log/checkpoint").with(member(other, "AUDITOR")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mvc.perform(post("/api/v1/audit-log/verification").with(auditor)
                        .contentType("application/json").content(otherCheckpoint))
                .andExpect(status().isForbidden());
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
                        (id, tenant_id, identity_id, display_name, membership_type, status, roles, authorization_version)
                    VALUES (?, ?, ?, 'Test Member', 'RESIDENT', 'APPROVED', jsonb_build_array(?::text), 1)
                    """, UUID.randomUUID(), tenant, identity, role);
        });
        return jwt().jwt(token -> token.subject(uid)
                        .claim("userId", identity.toString()).claim("tenantId", tenant.toString())
                        .claim("authorizationVersion", 1).claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private UUID society() {
        UUID tenant = UUID.randomUUID();
        inTenant(tenant, () -> insertSociety(tenant));
        return tenant;
    }

    private int insertSociety(UUID tenant) {
        return jdbc.update("""
                INSERT INTO society (id, tenant_id, name, address, state)
                VALUES (?, ?, 'Audit Society', 'Test address', 'MH')
                """, tenant, tenant);
    }

    private void tamper(UUID tenant, String... mutations) throws SQLException {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var sql = connection.createStatement()) {
            connection.setAutoCommit(false);
            sql.execute("ALTER TABLE audit_log DISABLE TRIGGER audit_log_immutable");
            for (String mutation : mutations) {
                try (var change = connection.prepareStatement(mutation)) {
                    change.setObject(1, tenant);
                    change.executeUpdate();
                }
            }
            sql.execute("ALTER TABLE audit_log ENABLE TRIGGER audit_log_immutable");
            connection.commit();
        }
    }

    private void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private int append(UUID tenant, UUID operation) {
        return jdbc.update("""
                INSERT INTO audit_log (tenant_id, action, operation_id) VALUES (?, 'DATA_DELETED', ?)
                """, tenant, operation);
    }

    private UUID bankRevision(UUID tenant) {
        return inTenant(tenant, () -> jdbc.queryForObject("SELECT id FROM vendor_bank_revision", UUID.class));
    }

    private <T> T inTenant(UUID tenant, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return work.get();
        });
    }
}
