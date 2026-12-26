package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.audit.AuditLog;
import com.societix.platform.tenancy.RequestTenantContext;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-42: an auditor filters the audit log by record, actor and time, inside their own society. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AuditLogFiltersIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired AuditLog reader;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper jsonMapper;
    @Autowired PostgreSQLContainer postgres;

    @Test
    void entriesNameTheirRecordAndTheActingMembershipOfTheRequest() {
        UUID tenant = society();
        Member treasurer = member(tenant, "TREASURER");
        UUID vendor = inTenant(tenant, () -> VendorTestData.vendorWithBankAccount(jdbc, tenant, "Cleaner"));
        UUID payout = UUID.randomUUID();

        // As a request does: the filter binds the society and the verified identity.
        try (var ignored = RequestTenantContext.bind(tenant, treasurer.identity())) {
            transactions.executeWithoutResult(status -> insertPayout(tenant, vendor, payout));
        }
        // Background work binds no actor.
        inTenant(tenant, () -> approveAsUpgradedApp(vendor, payout));

        List<AuditLog.Entry> entries = inTenant(tenant, () -> reader.page(tenant, 0, 100));
        assertThat(entries).extracting(AuditLog.Entry::action)
                .containsExactly("VENDOR_BANK_REVISION_PROPOSED", "PAYOUT_REQUESTED", "PAYOUT_APPROVED");
        assertThat(entries).extracting(AuditLog.Entry::resourceType)
                .containsExactly("vendor_bank_revision", "vendor_payout", "vendor_payout");
        assertThat(entries.get(1).resourceId()).isEqualTo(payout);
        assertThat(entries.get(1).actorMembershipId()).isEqualTo(treasurer.membership());
        assertThat(entries.get(2).actorMembershipId()).isNull();

        // A bound finer than PostgreSQL's microseconds: from stays inclusive and to stays exclusive.
        AuditLog.Entry requested = entries.get(1);
        java.time.Instant recordedAt = requested.recordedAt().toInstant();
        java.time.Instant justAfter = recordedAt.plusNanos(400);
        assertThat(inTenant(tenant, () -> reader.page(tenant,
                        new AuditLog.Filter(null, payout, null, justAfter, null), 0, 100)))
                .extracting(AuditLog.Entry::action).doesNotContain("PAYOUT_REQUESTED");
        assertThat(inTenant(tenant, () -> reader.page(tenant,
                        new AuditLog.Filter(null, payout, null, null, justAfter), 0, 100)))
                .extracting(AuditLog.Entry::action).contains("PAYOUT_REQUESTED");
    }

    @Test
    void theUnfilteredPageKeepsItsReadOnlyTransaction() throws Exception {
        var method = Class.forName("com.societix.platform.audit.internal.JdbcAuditLog")
                .getMethod("page", UUID.class, long.class, int.class);
        var transactional = method.getAnnotation(org.springframework.transaction.annotation.Transactional.class);
        assertThat(transactional).isNotNull();
        assertThat(transactional.readOnly()).isTrue();
    }

    @Test
    void auditorFiltersByRecordActorAndTimeAndPagesWithinTheFilter() throws Exception {
        UUID tenant = society();
        Member auditor = member(tenant, "AUDITOR");
        Member treasurer = member(tenant, "TREASURER");
        Member secretary = member(tenant, "SECRETARY");
        UUID vendor = inTenant(tenant, () -> VendorTestData.vendorWithBankAccount(jdbc, tenant, "Lift"));
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        try (var ignored = RequestTenantContext.bind(tenant, treasurer.identity())) {
            transactions.executeWithoutResult(status -> insertPayout(tenant, vendor, first));
        }
        try (var ignored = RequestTenantContext.bind(tenant, secretary.identity())) {
            transactions.executeWithoutResult(status -> insertPayout(tenant, vendor, second));
            transactions.executeWithoutResult(status -> approveAsUpgradedApp(vendor, first));
        }

        mvc.perform(get("/api/v1/audit-log").with(auditor.token())
                        .param("resourceType", "vendor_payout").param("resourceId", first.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].action").value(Matchers.contains("PAYOUT_REQUESTED", "PAYOUT_APPROVED")))
                .andExpect(jsonPath("$.items[*].resourceId").value(Matchers.everyItem(Matchers.is(first.toString()))));
        mvc.perform(get("/api/v1/audit-log").with(auditor.token())
                        .param("actorMembershipId", secretary.membership().toString()))
                .andExpect(jsonPath("$.items[*].action").value(Matchers.contains("PAYOUT_REQUESTED", "PAYOUT_APPROVED")))
                .andExpect(jsonPath("$.items[0].resourceId").value(second.toString()))
                .andExpect(jsonPath("$.items[1].resourceId").value(first.toString()));
        mvc.perform(get("/api/v1/audit-log").with(auditor.token()).param("resourceType", "vendor_payout"))
                .andExpect(jsonPath("$.items.length()").value(3));

        // Pages keep the filter and the page limit.
        JsonNode page = json(mvc.perform(get("/api/v1/audit-log").with(auditor.token())
                        .param("resourceType", "vendor_payout").param("limit", "2"))
                .andExpect(jsonPath("$.items.length()").value(2)));
        mvc.perform(get("/api/v1/audit-log").with(auditor.token()).param("resourceType", "vendor_payout")
                        .param("limit", "2").param("cursor", page.get("nextCursor").stringValue()))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].action").value("PAYOUT_APPROVED"))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());

        // Time window: from is inclusive, to is exclusive.
        JsonNode all = json(mvc.perform(get("/api/v1/audit-log").with(auditor.token())));
        String secondTime = all.get("items").get(2).get("recordedAt").stringValue();
        String lastTime = all.get("items").get(3).get("recordedAt").stringValue();
        mvc.perform(get("/api/v1/audit-log").with(auditor.token()).param("from", secondTime).param("to", lastTime))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].resourceId").value(second.toString()));

        // The new fields sit outside the hash chain, which still verifies.
        String checkpoint = mvc.perform(get("/api/v1/audit-log/checkpoint").with(auditor.token()))
                .andReturn().getResponse().getContentAsString();
        mvc.perform(post("/api/v1/audit-log/verification").with(auditor.token())
                        .contentType("application/json").content(checkpoint))
                .andExpect(jsonPath("$.valid").value(true));
    }

    @Test
    void filtersNeverWidenTheSocietyAndAreValidated() throws Exception {
        UUID tenant = society();
        UUID other = society();
        Member auditor = member(tenant, "AUDITOR");
        Member otherTreasurer = member(other, "TREASURER");
        UUID vendor = inTenant(other, () -> VendorTestData.vendorWithBankAccount(jdbc, other, "Guard"));
        UUID otherPayout = UUID.randomUUID();
        try (var ignored = RequestTenantContext.bind(other, otherTreasurer.identity())) {
            transactions.executeWithoutResult(status -> insertPayout(other, vendor, otherPayout));
        }

        mvc.perform(get("/api/v1/audit-log").with(auditor.token())
                        .param("resourceType", "vendor_payout").param("resourceId", otherPayout.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/v1/audit-log").with(auditor.token())
                        .param("actorMembershipId", otherTreasurer.membership().toString()))
                .andExpect(jsonPath("$.items.length()").value(0));

        mvc.perform(get("/api/v1/audit-log").with(auditor.token()).param("resourceType", "Vendor Payout"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        mvc.perform(get("/api/v1/audit-log").with(auditor.token())
                        .param("from", "2026-12-20T10:00:00Z").param("to", "2026-12-20T10:00:00Z"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/audit-log").with(auditor.token()).param("from", "yesterday"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/audit-log").with(auditor.token()).param("resourceType", "vendor_payout")
                        .param("limit", "101"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void everyFilterHasAnIndex() throws SQLException {
        assertThat(jdbc.queryForList(
                        "SELECT indexname FROM pg_indexes WHERE tablename = 'audit_log' ORDER BY indexname", String.class))
                .contains("audit_log_by_resource", "audit_log_by_actor", "audit_log_by_time");
        UUID tenant = society();
        // The plan is a cost choice. For a society with one entry, its primary-key range costs the same as the
        // resource index, and which one the planner keeps depends on how large the shared test database's
        // indexes have grown. A society with many entries, with statistics that say so, is the case the index
        // is for, so the test builds one and analyses the table as its owner.
        transactions.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            jdbc.update("INSERT INTO audit_log (tenant_id, action, operation_id) "
                    + "SELECT ?, 'DATA_DELETED', gen_random_uuid() FROM generate_series(1, 2000)", tenant);
        });
        try (Connection owner = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                Statement analyse = owner.createStatement()) {
            analyse.execute("ANALYZE audit_log");
        }
        String plan = transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            jdbc.execute("SET LOCAL enable_seqscan = off");
            return String.join("\n", jdbc.queryForList(
                    "EXPLAIN SELECT * FROM audit_log WHERE tenant_id = '" + tenant + "' AND resource_type = 'vendor_payout' "
                            + "AND resource_id = '" + UUID.randomUUID() + "' AND chain_position > 0 ORDER BY chain_position",
                    String.class));
        });
        assertThat(plan).contains("audit_log_by_resource");
    }

    private void insertPayout(UUID tenant, UUID vendor, UUID payout) {
        jdbc.update("""
                INSERT INTO vendor_payout (id, tenant_id, vendor_id, vendor_reference, payout_date,
                    base_amount_minor, gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key)
                VALUES (?, ?, ?, 'vendor', '2026-06-01', 100, 0, 0, ?, ?)
                """, payout, tenant, vendor, UUID.randomUUID(), "test-" + payout);
    }

    private record Member(UUID identity, UUID membership, RequestPostProcessor token) {}

    private Member member(UUID tenant, String role) {
        UUID identity = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        String uid = "soc42-" + identity;
        inTenant(tenant, () -> {
            jdbc.update("INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, decode('00', 'hex'))",
                    identity, uid);
            return jdbc.update("""
                    INSERT INTO society_membership
                        (id, tenant_id, identity_id, membership_type, status, roles, authorization_version)
                    VALUES (?, ?, ?, 'RESIDENT', 'APPROVED', jsonb_build_array(?::text), 1)
                    """, membership, tenant, identity, role);
        });
        RequestPostProcessor token = jwt().jwt(jwt -> jwt.subject(uid)
                        .claim("userId", identity.toString()).claim("tenantId", tenant.toString())
                        .claim("authorizationVersion", 1).claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
        return new Member(identity, membership, token);
    }

    private JsonNode json(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private UUID society() {
        UUID tenant = UUID.randomUUID();
        inTenant(tenant, () -> jdbc.update(
                "INSERT INTO society (id, tenant_id, name, address, state) VALUES (?, ?, 'Audit Filters', 'Test address', 'MH')",
                tenant, tenant));
        return tenant;
    }

    private <T> T inTenant(UUID tenant, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return work.get();
        });
    }

    /** Approves the payout in the caller's transaction, marked as the upgraded app does (SOC-112 rollout boundary). */
    private int approveAsUpgradedApp(UUID vendor, UUID payout) {
        jdbc.queryForObject("SELECT set_config('societix.payout_writer', 'v23', true)", String.class);
        return jdbc.update("UPDATE vendor_payout SET status = 'APPROVED', checker_id = ?, approved_at = now(), "
                + "vendor_bank_revision_id = (SELECT id FROM vendor_bank_revision WHERE vendor_id = ?) WHERE id = ?",
                UUID.randomUUID(), vendor, payout);
    }
}
