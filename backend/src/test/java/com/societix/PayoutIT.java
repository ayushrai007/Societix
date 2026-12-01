package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-106 acceptance coverage against the real PostgreSQL Testcontainer. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PayoutIT {

    private final MockMvc mockMvc;
    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;

    @Autowired
    PayoutIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mockMvc = mockMvc;
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Test
    void payoutNeedsDifferentApproverThanRequester() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "different-checker").get("id"));

        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "same-person-approval"))
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-409-PAYOUT"));

        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "different-person-approval"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.checkerId").value(fixture.checker().toString()));
    }

    @Test
    void tdsAndGstAreRecordedOnPayout() throws Exception {
        Fixture fixture = fixture();

        JsonNode payout = request(fixture.tenant(), fixture.maker(), "tax-recording");

        assertThat(payout.get("baseAmountMinor").longValue()).isEqualTo(100_000);
        assertThat(payout.get("gstInputTaxMinor").longValue()).isEqualTo(18_000);
        assertThat(payout.get("tdsWithheldMinor").longValue()).isEqualTo(2_000);
        assertThat(payout.get("netAmountMinor").longValue()).isEqualTo(116_000);
        Map<String, Object> stored = inTenant(fixture.tenant(), () -> jdbcTemplate.queryForMap(
                        "select base_amount_minor, gst_input_tax_minor, tds_withheld_minor, net_amount_minor "
                                + "from vendor_payout where id = ?",
                        uuid(payout.get("id"))));
        assertThat(stored)
                .containsEntry("base_amount_minor", 100_000L)
                .containsEntry("gst_input_tax_minor", 18_000L)
                .containsEntry("tds_withheld_minor", 2_000L)
                .containsEntry("net_amount_minor", 116_000L);
    }

    @Test
    void unapprovedPayoutCannotExecute() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "unapproved").get("id"));

        mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", "execute-unapproved"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("An unapproved payout cannot execute"));

        assertThat(count(fixture.tenant(), "ledger_transaction", "source_type = 'VENDOR_PAYOUT'"))
                .isZero();
        assertThat(count(fixture.tenant(), "payout_action", "payout_id = '" + payoutId + "'"))
                .isEqualTo(1);
    }

    @Test
    void approvedPayoutPostsBalancedTaxJournalExactlyOnceAndKeepsAuditTrail() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "execute-once").get("id"));
        approve(fixture, payoutId, "approve-once");

        String first = mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", "execute-once"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXECUTED"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        UUID transactionId = uuid(jsonMapper.readTree(first).get("ledgerTransactionId"));

        mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", "execute-retry"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ledgerTransactionId").value(transactionId.toString()));

        String journal = inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                """
                SELECT string_agg(a.code || ':' || e.debit_minor || ':' || e.credit_minor, ',' ORDER BY a.code)
                FROM ledger_entry e JOIN ledger_account a ON a.tenant_id = e.tenant_id AND a.id = e.account_id
                WHERE e.txn_id = ?
                """,
                String.class,
                transactionId));
        assertThat(journal).isEqualTo("1000:0:116000,1300:18000:0,2100:0:2000,5000:100000:0");
        assertThat(inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                        "select sum(debit_minor) = sum(credit_minor) from ledger_entry where txn_id = ?",
                        Boolean.class,
                        transactionId)))
                .isTrue();
        assertThat(count(fixture.tenant(), "ledger_transaction", "source_ref = '" + payoutId + "'"))
                .isEqualTo(1);
        assertThat(count(fixture.tenant(), "payout_action", "payout_id = '" + payoutId + "'"))
                .isEqualTo(3);
        assertThat(count(fixture.tenant(), "outbox", "payload ->> 'payoutId' = '" + payoutId + "'"))
                .isEqualTo(3);
    }

    @Test
    void payoutEndpointsEnforceMakerCheckerRoles() throws Exception {
        Fixture fixture = fixture();
        mockMvc.perform(post("/api/v1/payouts")
                        .with(actor(fixture.tenant(), fixture.maker(), "OWNER"))
                        .header("Idempotency-Key", "owner-denied")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody()))
                .andExpect(status().isForbidden());

        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "role-check").get("id"));
        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.checker(), "TREASURER"))
                        .header("Idempotency-Key", "treasurer-cannot-check"))
                .andExpect(status().isForbidden());
    }

    @Test
    void payoutTablesFailClosedAndIsolateSocieties() throws Exception {
        Fixture societyA = fixture();
        Fixture societyB = fixture();
        UUID payoutA = uuid(request(societyA.tenant(), societyA.maker(), "tenant-a").get("id"));
        UUID payoutB = uuid(request(societyB.tenant(), societyB.maker(), "tenant-b").get("id"));

        for (String table : new String[] {"vendor_payout", "payout_action"}) {
            assertThat(count(societyA.tenant(), table, "tenant_id = '" + societyB.tenant() + "'"))
                    .isZero();
            assertThat(count(societyB.tenant(), table, "tenant_id = '" + societyA.tenant() + "'"))
                    .isZero();
            assertThat(count(null, table, "true")).isZero();
            assertThat(count("invalid-uuid", table, "true")).isZero();
        }
        assertThat(inTenant(societyA.tenant(), () -> jdbcTemplate.update(
                        "update vendor_payout set status = 'APPROVED', checker_id = ?, approved_at = now() where id = ?",
                        societyA.checker(),
                        payoutB)))
                .isZero();
        assertThat(count(societyA.tenant(), "vendor_payout", "id = '" + payoutA + "'"))
                .isEqualTo(1);
    }

    @Test
    void databaseRejectsBypassingMakerCheckerAndApprovalState() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "database-guard").get("id"));

        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> jdbcTemplate.update(
                        "update vendor_payout set status = 'APPROVED', checker_id = ?, approved_at = now() where id = ?",
                        fixture.maker(),
                        payoutId)))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("23514");
        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> jdbcTemplate.update(
                        "update vendor_payout set status = 'EXECUTED', checker_id = ?, approved_at = now(), "
                                + "executed_at = now(), ledger_transaction_id = gen_random_uuid() where id = ?",
                        fixture.checker(),
                        payoutId)))
                .rootCause()
                .isInstanceOf(SQLException.class);
    }

    private Fixture fixture() {
        Society society = onboarding.onboard(new CreateSocietyRequest(
                "Payout Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH"));
        inTenant(society.getId(), () -> jdbcTemplate.update(
                "insert into accounting_period(tenant_id, starts_on, ends_on) values (?, '2026-04-01', '2027-03-31')",
                society.getId()));
        return new Fixture(society.getId(), member(society.getId()), member(society.getId()));
    }

    /** Creates an approved society member so the SOC-12 membership filter accepts the token. */
    private UUID member(UUID tenantId) {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                userId,
                firebaseUid(userId),
                new byte[] {1});
        inTenant(tenantId, () -> jdbcTemplate.update(
                "insert into society_membership (id, tenant_id, identity_id, membership_type, status, "
                        + "authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(),
                tenantId,
                userId));
        return userId;
    }

    private String firebaseUid(UUID userId) {
        return "payout-it-" + userId;
    }

    private JsonNode request(UUID tenantId, UUID makerId, String key) throws Exception {
        String response = mockMvc.perform(post("/api/v1/payouts")
                        .with(actor(tenantId, makerId, "TREASURER"))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody()))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return jsonMapper.readTree(response);
    }

    private void approve(Fixture fixture, UUID payoutId, String key) throws Exception {
        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", key))
                .andExpect(status().isOk());
    }

    private String requestBody() {
        return """
                {
                  "vendorReference": "vendor-42",
                  "payoutDate": "2026-11-23",
                  "baseAmountMinor": 100000,
                  "gstInputTaxMinor": 18000,
                  "tdsWithheldMinor": 2000
                }
                """;
    }

    private RequestPostProcessor actor(UUID tenantId, UUID userId, String role) {
        return jwt()
                .jwt(token -> token
                        .subject(firebaseUid(userId))
                        .claim("tenantId", tenantId.toString())
                        .claim("userId", userId.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", java.util.List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private int count(Object tenantId, String table, String predicate) {
        return inTenant(tenantId, () -> jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    private UUID uuid(JsonNode node) {
        return UUID.fromString(node.asText());
    }

    private <T> T inTenant(Object tenantId, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject(
                    "select set_config('app.tenant_id', ?, true)",
                    String.class,
                    tenantId == null ? "" : tenantId.toString());
            return work.get();
        });
    }

    private record Fixture(UUID tenant, UUID maker, UUID checker) {}
}
