package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalEngine;
import com.societix.platform.approval.ApprovalLevelSpec;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalRoundStatus;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-114 acceptance coverage: approval policies, rounds, decisions, the inbox and payouts on the engine. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ApprovalChainIT {

    private final MockMvc mockMvc;
    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;
    private final ApprovalEngine engine;
    private final Map<UUID, UUID> vendors = new java.util.concurrent.ConcurrentHashMap<>();
    @Autowired
    private com.societix.treasury.internal.PayoutService payoutService;
    @Autowired
    private com.societix.treasury.internal.VendorService vendorService;

    @Autowired
    ApprovalChainIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper, PlatformTransactionManager transactionManager, ApprovalEngine engine) {
        this.mockMvc = mockMvc;
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.engine = engine;
    }

    @Test
    void payoutsRunThroughTheEngineWithTheDefaultPolicy() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = requestPayout(fixture, "default-request");

        // The default policy: one level for every amount, one approval.
        mockMvc.perform(get("/api/v1/approvals/policies/PAYOUT")
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.levels.length()").value(1))
                .andExpect(jsonPath("$.levels[0].thresholdMinor").isEmpty())
                .andExpect(jsonPath("$.levels[0].requiredApprovals").value(1));

        JsonNode round = onlyInboxItem(fixture.tenant(), fixture.checker());
        assertThat(round.get("subjectType").asText()).isEqualTo("PAYOUT");
        assertThat(round.get("subjectId").asText()).isEqualTo(payoutId.toString());
        assertThat(round.get("finalLevel").asInt()).isEqualTo(1);

        // The SOC-106 endpoint still approves with one checker, and the round closes with it.
        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "default-approve")
                        .header("If-Match", payoutVersion(fixture.tenant(), payoutId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertThat(roundStatus(fixture.tenant(), UUID.fromString(round.get("id").asText()))).isEqualTo("APPROVED");
        assertThat(inbox(fixture.tenant(), fixture.checker()).get("items")).isEmpty();
    }

    @Test
    void theMakerCanNeverApproveAndAStaleVersionIsRefused() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = requestPayout(fixture, "maker-request");
        JsonNode round = onlyInboxItem(fixture.tenant(), fixture.checker());
        UUID roundId = UUID.fromString(round.get("id").asText());
        long version = round.get("version").asLong();

        // The maker sees nothing to decide, and a decision of theirs is refused.
        assertThat(inbox(fixture.tenant(), fixture.maker()).get("items")).isEmpty();
        decide(fixture.tenant(), fixture.maker(), roundId, "APPROVE", version, null, "maker-decision")
                .andExpect(status().isConflict());

        decide(fixture.tenant(), fixture.checker(), roundId, "APPROVE", version + 1, null, "stale-decision")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));

        decide(fixture.tenant(), fixture.checker(), roundId, "APPROVE", version, null, "fresh-decision")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertThat(payoutStatus(fixture.tenant(), payoutId)).isEqualTo("APPROVED");

        // The database refuses a maker decision even without the engine.
        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> jdbcTemplate.update("""
                INSERT INTO approval_decision (tenant_id, id, round_id, round_maker_id, level_no, decider_id,
                    decision, round_version, decided_at)
                VALUES (?, ?, ?, ?, 1, ?, 'APPROVE', 1, now())
                """, fixture.tenant(), UUID.randomUUID(), roundId, fixture.maker(), fixture.maker())))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aRejectionFromTheInboxRejectsThePayout() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = requestPayout(fixture, "reject-request");
        JsonNode round = onlyInboxItem(fixture.tenant(), fixture.checker());
        UUID roundId = UUID.fromString(round.get("id").asText());

        decide(fixture.tenant(), fixture.checker(), roundId, "REJECT", round.get("version").asLong(), null,
                "reject-without-reason")
                .andExpect(status().isBadRequest());
        decide(fixture.tenant(), fixture.checker(), roundId, "REJECT", round.get("version").asLong(),
                "Quote not attached", "reject-with-reason")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        assertThat(payoutStatus(fixture.tenant(), payoutId)).isEqualTo("REJECTED");
    }

    @Test
    void anAmountAboveAThresholdAddsALevelAndRoundsKeepTheirPinnedVersion() throws Exception {
        Fixture fixture = fixture();
        UUID secondChecker = member(fixture.tenant());
        // The payout below nets 116000 paise, above the 50000 threshold of level 2.
        String policy = mockMvc.perform(put("/api/v1/approvals/policies/PAYOUT")
                        .with(actor(fixture.tenant(), fixture.secretary(), "SECRETARY"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"levels": [{"thresholdMinor": null, "requiredApprovals": 1},
                                            {"thresholdMinor": 50000, "requiredApprovals": 1}]}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        int pinned = jsonMapper.readTree(policy).get("version").asInt();

        UUID payoutId = requestPayout(fixture, "threshold-request");
        JsonNode round = onlyInboxItem(fixture.tenant(), fixture.checker());
        UUID roundId = UUID.fromString(round.get("id").asText());
        assertThat(round.get("finalLevel").asInt()).isEqualTo(2);
        assertThat(round.get("policyVersion").asInt()).isEqualTo(pinned);

        // A newer policy does not change the open round.
        mockMvc.perform(put("/api/v1/approvals/policies/PAYOUT")
                        .with(actor(fixture.tenant(), fixture.secretary(), "SECRETARY"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"levels\": [{\"thresholdMinor\": null, \"requiredApprovals\": 1}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(pinned + 1));

        decide(fixture.tenant(), fixture.checker(), roundId, "APPROVE", round.get("version").asLong(), null,
                "level-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.currentLevel").value(2))
                .andExpect(jsonPath("$.policyVersion").value(pinned));
        assertThat(payoutStatus(fixture.tenant(), payoutId)).isEqualTo("REQUESTED");
        assertThat(inbox(fixture.tenant(), fixture.checker()).get("items")).isEmpty();

        JsonNode level2 = onlyInboxItem(fixture.tenant(), secondChecker);
        decide(fixture.tenant(), secondChecker, roundId, "APPROVE", level2.get("version").asLong(), null, "level-2")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertThat(payoutStatus(fixture.tenant(), payoutId)).isEqualTo("APPROVED");
    }

    @Test
    void aChangedSubjectReopensApproval() throws Exception {
        Fixture fixture = fixture();
        UUID other = member(fixture.tenant());
        engine.definePolicy(fixture.tenant(), fixture.secretary(), "TEST_SUBJECT",
                List.of(new ApprovalLevelSpec(null, 2)));
        UUID subject = UUID.randomUUID();
        ApprovalRound first = engine.open(fixture.tenant(), "TEST_SUBJECT", subject, "digest-a", 1_000L, fixture.maker());
        assertThat(engine.open(fixture.tenant(), "TEST_SUBJECT", subject, "digest-a", 1_000L, fixture.maker()).id())
                .isEqualTo(first.id());
        ApprovalRound afterOne = engine.decide(fixture.tenant(), first.id(), fixture.checker(),
                ApprovalDecisionType.APPROVE, null, first.version());
        assertThat(afterOne.approvalsAtLevel()).isEqualTo(1);
        assertThat(afterOne.status()).isEqualTo(ApprovalRoundStatus.PENDING);

        ApprovalRound reopened = engine.open(fixture.tenant(), "TEST_SUBJECT", subject, "digest-b", 1_000L,
                fixture.maker());
        assertThat(reopened.id()).isNotEqualTo(first.id());
        assertThat(reopened.approvalsAtLevel()).isZero();
        assertThat(roundStatus(fixture.tenant(), first.id())).isEqualTo("SUPERSEDED");

        // The superseded round takes no more decisions; the new one needs both approvals again.
        assertThatThrownBy(() -> engine.decide(fixture.tenant(), first.id(), other, ApprovalDecisionType.APPROVE,
                null, afterOne.version() + 1))
                .isInstanceOf(ResponseStatusException.class);
        ApprovalRound one = engine.decide(fixture.tenant(), reopened.id(), fixture.checker(),
                ApprovalDecisionType.APPROVE, null, reopened.version());
        ApprovalRound two = engine.decide(fixture.tenant(), reopened.id(), other, ApprovalDecisionType.APPROVE, null,
                one.version());
        assertThat(two.status()).isEqualTo(ApprovalRoundStatus.APPROVED);

        // The inbox lists modules' rounds side by side: another subject type shows next to payouts.
        engine.open(fixture.tenant(), "TEST_SUBJECT", UUID.randomUUID(), "digest-c", null, fixture.maker());
        requestPayout(fixture, "mixed-inbox");
        JsonNode items = inbox(fixture.tenant(), other).get("items");
        assertThat(items.findValuesAsString("subjectType")).containsExactlyInAnyOrder("TEST_SUBJECT", "PAYOUT");
    }

    @Test
    void cancellingAPayoutClosesItsRound() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = requestPayout(fixture, "cancel-request");
        UUID roundId = UUID.fromString(onlyInboxItem(fixture.tenant(), fixture.checker()).get("id").asText());
        mockMvc.perform(post("/api/v1/payouts/{id}/cancel", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", "cancel-it")
                        .header("If-Match", payoutVersion(fixture.tenant(), payoutId)))
                .andExpect(status().isOk());
        assertThat(roundStatus(fixture.tenant(), roundId)).isEqualTo("CLOSED");
        assertThat(inbox(fixture.tenant(), fixture.checker()).get("items")).isEmpty();
    }

    /**
     * Review of PR #83: a partial approval under a two-level policy leaves the payout requested. A retry
     * with the same Idempotency-Key, after the first response was lost, replays that decision: over HTTP
     * and in the payout service itself, and no second decision is recorded.
     */
    @Test
    void aRetriedPartialApprovalReplaysAndRecordsNoSecondDecision() throws Exception {
        Fixture fixture = fixture();
        UUID secondChecker = member(fixture.tenant());
        twoLevelPolicy(fixture);
        UUID payoutId = requestPayout(fixture, "partial-request");
        UUID roundId = UUID.fromString(onlyInboxItem(fixture.tenant(), fixture.checker()).get("id").asText());
        String version = payoutVersion(fixture.tenant(), payoutId);

        String first = approvePayout(fixture.tenant(), fixture.checker(), payoutId, "partial-approve", version)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REQUESTED"))
                .andReturn().getResponse().getContentAsString();
        // The response is lost and the client retries with the same key.
        String retried = approvePayout(fixture.tenant(), fixture.checker(), payoutId, "partial-approve", version)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(jsonMapper.readTree(retried)).isEqualTo(jsonMapper.readTree(first));
        // The service replays it too, without the HTTP idempotency record.
        com.societix.treasury.domain.VendorPayout again = payoutService.approve(fixture.tenant(), fixture.checker(),
                payoutId, Long.parseLong(version), "partial-approve");
        assertThat(again.status()).isEqualTo(com.societix.treasury.domain.PayoutStatus.REQUESTED);
        assertThat(decisions(fixture.tenant(), roundId)).isEqualTo(1);
        assertThat(keyOfDecision(fixture.tenant(), roundId, fixture.checker())).isEqualTo("partial-approve");

        approvePayout(fixture.tenant(), secondChecker, payoutId, "partial-second", version)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertThat(decisions(fixture.tenant(), roundId)).isEqualTo(2);
    }

    /**
     * Review of PR #83: approval rounds are pinned to the vendor's bank account. An approval given while
     * account A was current does not count once account B is approved: the round is superseded, the
     * next checker starts a new round that needs both levels again, the old key is refused, and the
     * payout is submitted to account B only after full re-approval.
     */
    @Test
    void aBankAccountChangeRestartsAMultiCheckerApproval() throws Exception {
        Fixture fixture = fixture();
        UUID secondChecker = member(fixture.tenant());
        twoLevelPolicy(fixture);
        UUID vendorId = vendors.get(fixture.tenant());
        UUID payoutId = requestPayout(fixture, "bank-change-request");
        UUID firstRound = UUID.fromString(onlyInboxItem(fixture.tenant(), fixture.checker()).get("id").asText());

        approvePayout(fixture.tenant(), fixture.checker(), payoutId, "account-a-first",
                payoutVersion(fixture.tenant(), payoutId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REQUESTED"));

        UUID accountB = vendorService.proposeBankRevision(fixture.tenant(), fixture.maker(), vendorId, "account-b",
                        "50100999999999", "HDFC0001234", "Sparkle Housekeeping LLP")
                .id();
        vendorService.approveBankRevision(fixture.tenant(), fixture.secretary(), vendorId, accountB, 0);
        assertThat(roundStatus(fixture.tenant(), firstRound)).isEqualTo("SUPERSEDED");
        JsonNode secondRound = onlyInboxItem(fixture.tenant(), secondChecker);
        assertThat(secondRound.get("id").asText()).isNotEqualTo(firstRound.toString());
        assertThat(secondRound.get("currentLevel").asInt()).isEqualTo(1);

        // The second checker's approval is the first of the new round: the payout stays requested.
        approvePayout(fixture.tenant(), secondChecker, payoutId, "account-b-second",
                payoutVersion(fixture.tenant(), payoutId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REQUESTED"));
        assertThat(payoutStatus(fixture.tenant(), payoutId)).isEqualTo("REQUESTED");
        // The first checker's key approved account A and is refused, replay or not.
        approvePayout(fixture.tenant(), fixture.checker(), payoutId, "account-a-first",
                payoutVersion(fixture.tenant(), payoutId))
                .andExpect(status().isConflict());

        approvePayout(fixture.tenant(), fixture.checker(), payoutId, "account-b-first",
                payoutVersion(fixture.tenant(), payoutId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.vendorBankRevisionId").value(accountB.toString()));
        mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", "account-b-execute")
                        .header("If-Match", payoutVersion(fixture.tenant(), payoutId)))
                .andExpect(status().is2xxSuccessful())
                .andExpect(jsonPath("$.status").value("SUBMITTED"));
        assertThat(inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                "select vendor_bank_revision_id from vendor_payout where id = ?", UUID.class, payoutId)))
                .isEqualTo(accountB);
    }

    // ---- helpers -------------------------------------------------------------------------------------

    private void twoLevelPolicy(Fixture fixture) throws Exception {
        // The payouts here net 116000 paise, above the 50000 threshold of level 2.
        mockMvc.perform(put("/api/v1/approvals/policies/PAYOUT")
                        .with(actor(fixture.tenant(), fixture.secretary(), "SECRETARY"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"levels": [{"thresholdMinor": null, "requiredApprovals": 1},
                                            {"thresholdMinor": 50000, "requiredApprovals": 1}]}
                                """))
                .andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions approvePayout(UUID tenant, UUID checker, UUID payoutId,
            String key, String version) throws Exception {
        return mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                .with(actor(tenant, checker, "COMMITTEE_MEMBER"))
                .header("Idempotency-Key", key)
                .header("If-Match", version));
    }

    private int decisions(UUID tenant, UUID roundId) {
        return inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select count(*) from approval_decision where round_id = ?", Integer.class, roundId));
    }

    private String keyOfDecision(UUID tenant, UUID roundId, UUID decider) {
        return inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select idempotency_key from approval_decision where round_id = ? and decider_id = ?", String.class,
                roundId, decider));
    }

    private org.springframework.test.web.servlet.ResultActions decide(UUID tenant, UUID user, UUID roundId,
            String decision, long expectedVersion, String reason, String key) throws Exception {
        String body = jsonMapper.createObjectNode()
                .put("decision", decision)
                .put("expectedVersion", expectedVersion)
                .put("reason", reason)
                .toString();
        return mockMvc.perform(post("/api/v1/approvals/{id}/decisions", roundId)
                .with(actor(tenant, user, "COMMITTEE_MEMBER"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private JsonNode inbox(UUID tenant, UUID user) throws Exception {
        return jsonMapper.readTree(mockMvc.perform(get("/api/v1/approvals/inbox")
                        .with(actor(tenant, user, "COMMITTEE_MEMBER")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private JsonNode onlyInboxItem(UUID tenant, UUID user) throws Exception {
        JsonNode items = inbox(tenant, user).get("items");
        assertThat(items).hasSize(1);
        return items.get(0);
    }

    private UUID requestPayout(Fixture fixture, String key) throws Exception {
        String response = mockMvc.perform(post("/api/v1/payouts")
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"vendorId": "%s", "payoutDate": "2026-11-23", "baseAmountMinor": 100000,
                                 "gstInputTaxMinor": 18000, "tdsWithheldMinor": 2000}
                                """.formatted(vendors.get(fixture.tenant()))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(jsonMapper.readTree(response).get("id").asText());
    }

    private String payoutVersion(UUID tenant, UUID payoutId) {
        return Long.toString(inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select version from vendor_payout where id = ?", Long.class, payoutId)));
    }

    private String payoutStatus(UUID tenant, UUID payoutId) {
        return inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select status from vendor_payout where id = ?", String.class, payoutId));
    }

    private String roundStatus(UUID tenant, UUID roundId) {
        return inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select status from approval_round where id = ?", String.class, roundId));
    }

    private Fixture fixture() {
        Society society = onboarding.onboard(new CreateSocietyRequest(
                "Approval Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MANUAL"));
        inTenant(society.getId(), () -> jdbcTemplate.update(
                "insert into accounting_period(tenant_id, starts_on, ends_on) values (?, '2026-04-01', '2027-03-31')",
                society.getId()));
        UUID vendor = inTenant(society.getId(), () ->
                VendorTestData.vendorWithBankAccount(jdbcTemplate, society.getId(), "vendor-114"));
        vendors.put(society.getId(), vendor);
        return new Fixture(society.getId(), member(society.getId()), member(society.getId()), member(society.getId()));
    }

    private UUID member(UUID tenantId) {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                userId, "approval-it-" + userId, new byte[] {1});
        inTenant(tenantId, () -> jdbcTemplate.update(
                "insert into society_membership (id, tenant_id, identity_id, membership_type, status, "
                        + "authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(), tenantId, userId));
        return userId;
    }

    private RequestPostProcessor actor(UUID tenantId, UUID userId, String role) {
        return jwt()
                .jwt(token -> token
                        .subject("approval-it-" + userId)
                        .claim("tenantId", tenantId.toString())
                        .claim("userId", userId.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private <T> T inTenant(Object tenantId, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class,
                    tenantId.toString());
            return work.get();
        });
    }

    private record Fixture(UUID tenant, UUID maker, UUID checker, UUID secretary) {}
}
