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
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.data.PayoutLedgerRepository;
import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.ProviderPayoutConfirmation;
import com.societix.treasury.domain.VendorPayout;
import com.societix.treasury.internal.PayoutService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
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
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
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
    private final PayoutService payouts;
    private final PayoutLedgerRepository payoutLedger;
    private final PostgreSQLContainer postgres;
    private final Map<UUID, UUID> vendors = new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired
    private com.societix.treasury.internal.VendorService vendorService;

    @Autowired
    PayoutIT(
            MockMvc mockMvc,
            PayoutService payouts,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            PayoutLedgerRepository payoutLedger,
            PostgreSQLContainer postgres) {
        this.mockMvc = mockMvc;
        this.payouts = payouts;
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.payoutLedger = payoutLedger;
        this.postgres = postgres;
    }

    @Test
    void payoutNeedsDifferentApproverThanRequester() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "different-checker").get("id"));

        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "same-person-approval")
                        .header("If-Match", version(fixture.tenant(), payoutId)))
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-409-MAKER-CHECKER"));

        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "different-person-approval")
                        .header("If-Match", version(fixture.tenant(), payoutId)))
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
                        .header("Idempotency-Key", "execute-unapproved")
                        .header("If-Match", version(fixture.tenant(), payoutId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("An unapproved payout cannot execute"));

        assertThat(count(fixture.tenant(), "ledger_transaction", "source_type = 'VENDOR_PAYOUT'"))
                .isZero();
        assertThat(count(fixture.tenant(), "payout_action", "payout_id = '" + payoutId + "'"))
                .isEqualTo(1);
    }

    @Test
    void executeHandsPayoutToProviderWithoutPostingOrReportingExecution() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "submit-only").get("id"));
        approve(fixture, payoutId, "approve-submit-only");

        for (String key : new String[] {"execute-submit-only", "execute-submit-retry"}) {
            mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                            .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                            .header("Idempotency-Key", key)
                        .header("If-Match", version(fixture.tenant(), payoutId)))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.status").value("SUBMITTED"))
                    .andExpect(jsonPath("$.submittedAt").isNotEmpty())
                    .andExpect(jsonPath("$.ledgerTransactionId").isEmpty())
                    .andExpect(jsonPath("$.providerReference").isEmpty())
                    .andExpect(jsonPath("$.executedAt").isEmpty());
        }

        assertThat(count(fixture.tenant(), "ledger_transaction", "source_ref = '" + payoutId + "'"))
                .isZero();
        assertThat(count(fixture.tenant(), "payout_action", "payout_id = '" + payoutId + "'"))
                .isEqualTo(3);
        assertThat(count(fixture.tenant(), "outbox", "payload ->> 'payoutId' = '" + payoutId + "' "
                        + "and event_type = 'treasury.payout.submitted'"))
                .isEqualTo(1);
        assertThat(count(fixture.tenant(), "outbox", "payload ->> 'payoutId' = '" + payoutId + "' "
                        + "and event_type = 'treasury.payout.executed'"))
                .isZero();
    }

    @Test
    void verifiedProviderConfirmationPostsBalancedTaxJournalExactlyOnceAndKeepsAuditTrail() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = submitted(fixture, "confirm-once");
        ProviderPayoutConfirmation confirmation =
                new ProviderPayoutConfirmation(payoutId, "UTR-CONFIRM-1", "pa-event-1", 116_000);

        var executed = payouts.confirmProviderExecution(fixture.tenant(), confirmation);
        var redelivered = payouts.confirmProviderExecution(fixture.tenant(), confirmation);

        assertThat(executed.status().name()).isEqualTo("EXECUTED");
        assertThat(executed.providerReference()).isEqualTo("UTR-CONFIRM-1");
        assertThat(redelivered.ledgerTransactionId()).isEqualTo(executed.ledgerTransactionId());
        assertThatThrownBy(() -> payouts.confirmProviderExecution(
                        fixture.tenant(),
                        new ProviderPayoutConfirmation(payoutId, "UTR-CONFIRM-1", "pa-event-replay", 115_999)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessageContaining("amount");
        assertThatThrownBy(() -> payouts.confirmProviderExecution(
                        fixture.tenant(),
                        new ProviderPayoutConfirmation(payoutId, "UTR-OTHER", "pa-event-2", 116_000)))
                .isInstanceOf(PayoutConflictException.class);
        UUID transactionId = executed.ledgerTransactionId();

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
        assertThat(count(fixture.tenant(), "payout_action", "payout_id = '" + payoutId + "' "
                        + "and action = 'EXECUTED' and actor_id is null and idempotency_key = 'pa-event-1'"))
                .isEqualTo(1);
        assertThat(count(fixture.tenant(), "payout_action", "payout_id = '" + payoutId + "'"))
                .isEqualTo(4);
        assertThat(count(fixture.tenant(), "outbox", "payload ->> 'payoutId' = '" + payoutId + "'"))
                .isEqualTo(4);
        assertThat(count(fixture.tenant(), "outbox", "payload ->> 'payoutId' = '" + payoutId + "' "
                        + "and event_type = 'treasury.payout.executed' "
                        + "and payload ->> 'providerReference' = 'UTR-CONFIRM-1' "
                        + "and payload ->> 'ledgerTransactionId' = '" + transactionId + "'"))
                .isEqualTo(1);
    }

    @Test
    void providerConfirmationIsRejectedUnlessPayoutWasSubmittedForTheSameAmount() throws Exception {
        Fixture fixture = fixture();
        UUID approvedOnly = uuid(request(fixture.tenant(), fixture.maker(), "confirm-approved").get("id"));
        approve(fixture, approvedOnly, "approve-confirm-approved");
        UUID submittedPayout = submitted(fixture, "confirm-wrong-amount");

        assertThatThrownBy(() -> payouts.confirmProviderExecution(
                        fixture.tenant(),
                        new ProviderPayoutConfirmation(approvedOnly, "UTR-EARLY", "pa-event-early", 116_000)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessageContaining("submitted");
        assertThatThrownBy(() -> payouts.confirmProviderExecution(
                        fixture.tenant(),
                        new ProviderPayoutConfirmation(submittedPayout, "UTR-SHORT", "pa-event-short", 115_999)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessageContaining("amount");

        assertThat(count(fixture.tenant(), "ledger_transaction", "source_type = 'VENDOR_PAYOUT'"))
                .isZero();
        assertThat(count(fixture.tenant(), "vendor_payout", "id = '" + submittedPayout + "' "
                        + "and status = 'SUBMITTED'"))
                .isEqualTo(1);
    }

    @Test
    void executeRefusesPayoutsInClosingClosedAndUncoveredPeriods() throws Exception {
        Fixture closing = fixture();
        ownerUpdate(
                "update accounting_period set status = 'CLOSING', closing_started_by = gen_random_uuid(), "
                        + "closing_started_at = now() where tenant_id = ?",
                closing.tenant());
        assertSubmissionPeriodConflict(closing, "closing-period", LocalDate.now().toString());

        Fixture closed = fixture();
        ownerUpdate(
                "update accounting_period set status = 'CLOSING', closing_started_by = gen_random_uuid(), "
                        + "closing_started_at = now() where tenant_id = ?",
                closed.tenant());
        ownerUpdate(
                "update accounting_period set status = 'CLOSED', closed_by = gen_random_uuid(), closed_at = now() "
                        + "where tenant_id = ?",
                closed.tenant());
        assertSubmissionPeriodConflict(closed, "closed-period", LocalDate.now().toString());

        assertSubmissionPeriodConflict(fixture(), "uncovered-period", "2030-01-15");
    }

    @Test
    void confirmedPayoutStaysSubmittedWhenLedgerPrerequisitesChanged() throws Exception {
        Fixture closedPeriodFixture = fixture();
        UUID closedPeriodPayout = submitted(closedPeriodFixture, "closed-after-submit");
        ownerUpdate(
                "update accounting_period set status = 'CLOSING', closing_started_by = gen_random_uuid(), "
                        + "closing_started_at = now() where tenant_id = ?",
                closedPeriodFixture.tenant());
        ownerUpdate(
                "update accounting_period set status = 'CLOSED', closed_by = gen_random_uuid(), closed_at = now() "
                        + "where tenant_id = ?",
                closedPeriodFixture.tenant());

        assertThatThrownBy(() -> payouts.confirmProviderExecution(
                        closedPeriodFixture.tenant(),
                        new ProviderPayoutConfirmation(
                                closedPeriodPayout, "UTR-CLOSED", "pa-event-closed", 116_000)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessage("No open accounting period contains the payout date");
        assertConfirmationWasNotRecorded(closedPeriodFixture.tenant(), closedPeriodPayout);

        Fixture inactiveAccountFixture = fixture();
        UUID inactiveAccountPayout = submitted(inactiveAccountFixture, "inactive-after-submit");
        ownerUpdate(
                "update ledger_account set active = false where tenant_id = ? and code = '1000'",
                inactiveAccountFixture.tenant());

        assertThatThrownBy(() -> payouts.confirmProviderExecution(
                        inactiveAccountFixture.tenant(),
                        new ProviderPayoutConfirmation(
                                inactiveAccountPayout, "UTR-INACTIVE", "pa-event-inactive", 116_000)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessage("A required payout ledger account is unavailable");
        assertConfirmationWasNotRecorded(inactiveAccountFixture.tenant(), inactiveAccountPayout);
    }

    @Test
    void payoutLedgerMapsOnlyPostingPeriodTriggerRejectionsToPayoutConflict() throws Exception {
        Fixture closing = fixture();
        long closingPeriodId = periodId(closing.tenant());
        ownerUpdate(
                "update accounting_period set status = 'CLOSING', closing_started_by = gen_random_uuid(), "
                        + "closing_started_at = now() where tenant_id = ?",
                closing.tenant());
        assertPostingPeriodConflict(
                closing, new PostingPeriod(closingPeriodId, LocalDate.parse("2026-11-23"), LocalDate.parse("2026-11-23")));

        Fixture outside = fixture();
        assertPostingPeriodConflict(
                outside,
                new PostingPeriod(
                        periodId(outside.tenant()), LocalDate.parse("2028-01-01"), LocalDate.parse("2028-01-01")));

        Fixture missing = fixture();
        assertPostingPeriodConflict(
                missing,
                new PostingPeriod(Long.MAX_VALUE, LocalDate.parse("2026-11-23"), LocalDate.parse("2026-11-23")));

        Fixture duplicate = fixture();
        PostingPeriod openPeriod = new PostingPeriod(
                periodId(duplicate.tenant()), LocalDate.parse("2026-11-23"), LocalDate.parse("2026-11-23"));
        VendorPayout payout = payout(duplicate, "duplicate-ledger-post");
        assertThatThrownBy(() -> inTenant(duplicate.tenant(), () -> {
                    payoutLedger.post(payout, openPeriod, duplicate.maker().toString());
                    payoutLedger.post(payout, openPeriod, duplicate.maker().toString());
                    return null;
                }))
                .isInstanceOf(DataIntegrityViolationException.class)
                .isNotInstanceOf(PayoutConflictException.class);
    }

    @Test
    void payoutEndpointsEnforceMakerCheckerRoles() throws Exception {
        Fixture fixture = fixture();
        mockMvc.perform(post("/api/v1/payouts")
                        .with(actor(fixture.tenant(), fixture.maker(), "OWNER"))
                        .header("Idempotency-Key", "owner-denied")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody(fixture.tenant(), "2026-11-23")))
                .andExpect(status().isForbidden());

        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "role-check").get("id"));
        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.checker(), "TREASURER"))
                        .header("Idempotency-Key", "treasurer-cannot-check")
                        .header("If-Match", version(fixture.tenant(), payoutId)))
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

        UUID submittedB = submitted(societyB, "tenant-b-submitted");
        assertThatThrownBy(() -> payouts.confirmProviderExecution(
                        societyA.tenant(),
                        new ProviderPayoutConfirmation(submittedB, "UTR-CROSS", "pa-event-cross", 116_000)))
                .isInstanceOf(PayoutNotFoundException.class);
        assertThat(count(societyB.tenant(), "vendor_payout", "id = '" + submittedB + "' and status = 'SUBMITTED'"))
                .isEqualTo(1);
    }

    /**
     * SOC-13: the payout society is the verified request society. A payout id from another society in
     * the path finds nothing, and a service call naming another society inside society A's request is
     * refused before any row is read or written. The create body has no society field at all.
     */
    @Test
    void payoutRequestCannotBeRetargetedToAnotherSociety() throws Exception {
        Fixture societyA = fixture();
        Fixture societyB = fixture();
        UUID payoutB = uuid(request(societyB.tenant(), societyB.maker(), "retarget-b").get("id"));

        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutB)
                        .with(actor(societyA.tenant(), societyA.checker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "retarget-approve")
                        .header("If-Match", version(societyA.tenant(), payoutB)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-PAYOUT"));
        mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutB)
                        .with(actor(societyA.tenant(), societyA.maker(), "TREASURER"))
                        .header("Idempotency-Key", "retarget-execute")
                        .header("If-Match", version(societyA.tenant(), payoutB)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-PAYOUT"));

        try (RequestTenantContext.Binding ignored = RequestTenantContext.bind(societyA.tenant())) {
            assertThatThrownBy(() -> payouts.request(
                            societyB.tenant(),
                            societyA.maker(),
                            vendors.get(societyA.tenant()),
                            LocalDate.parse("2026-11-23"),
                            100_000,
                            18_000,
                            2_000,
                            "retarget-service-request"))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> payouts.approve(
                            societyB.tenant(), societyA.checker(), payoutB, 0, "retarget-service-approve"))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> payouts.submitForExecution(
                            societyB.tenant(), societyA.maker(), payoutB, 0, "retarget-service-execute"))
                    .isInstanceOf(AccessDeniedException.class);
        }
        assertThat(RequestTenantContext.current()).isEmpty();

        assertThat(count(societyB.tenant(), "vendor_payout", "true")).isEqualTo(1);
        assertThat(count(societyB.tenant(), "vendor_payout", "id = '" + payoutB + "' and status = 'REQUESTED'"))
                .isEqualTo(1);
        assertThat(count(societyB.tenant(), "payout_action", "payout_id = '" + payoutB + "'"))
                .isEqualTo(1);
        assertThat(count(societyA.tenant(), "vendor_payout", "true")).isZero();
    }

    /**
     * A payout approval that starts while a bank-account change is approved but not committed waits for
     * it, then approves against the new account. Without a shared lock order it would commit against the
     * superseded account, which submission then refuses and approval no longer re-approves.
     */
    @Test
    void payoutApprovalWaitsForAConcurrentBankAccountChange() throws Exception {
        Fixture fixture = fixture();
        UUID vendorId = vendors.get(fixture.tenant());
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "race").get("id"));
        UUID revision = vendorService.proposeBankRevision(fixture.tenant(), fixture.maker(), vendorId, "race-bank",
                        "50100999999999", "HDFC0001234", "Sparkle Housekeeping LLP")
                .id();
        java.util.concurrent.CountDownLatch bankApproved = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch commitBank = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<?> bankChange = pool.submit(() -> transactions.executeWithoutResult(status -> {
                vendorService.approveBankRevision(fixture.tenant(), fixture.checker(), vendorId, revision, 0);
                bankApproved.countDown();
                try {
                    commitBank.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(bankApproved.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            java.util.concurrent.Future<com.societix.treasury.domain.VendorPayout> approval =
                    pool.submit(() -> payouts.approve(fixture.tenant(), fixture.checker(), payoutId, 0, "race-approve"));
            Thread.sleep(1_000);
            assertThat(approval.isDone()).as("payout approval waits for the bank-account change").isFalse();

            commitBank.countDown();
            bankChange.get(30, java.util.concurrent.TimeUnit.SECONDS);
            com.societix.treasury.domain.VendorPayout approved =
                    approval.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(approved.status()).isEqualTo(com.societix.treasury.domain.PayoutStatus.APPROVED);
            assertThat(approved.vendorBankRevisionId()).isEqualTo(revision);
        } finally {
            commitBank.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void databaseRejectsBypassingMakerCheckerAndApprovalState() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), "database-guard").get("id"));

        // Marked as the upgraded app, so the maker-checker rule itself refuses this.
        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> {
                    jdbcTemplate.queryForObject("SELECT set_config('societix.payout_writer', 'v23', true)", String.class);
                    return jdbcTemplate.update(
                            "update vendor_payout set status = 'APPROVED', checker_id = ?, approved_at = now(), "
                                    + "vendor_bank_revision_id = (select id from vendor_bank_revision "
                                    + "where vendor_id = vendor_payout.vendor_id and upper_inf(valid_during)) where id = ?",
                            fixture.maker(),
                            payoutId);
                }))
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

        approve(fixture, payoutId, "database-guard-approve");
        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> jdbcTemplate.update(
                        "update vendor_payout set status = 'EXECUTED', submitted_at = now(), "
                                + "provider_reference = 'UTR-BYPASS', executed_at = now(), "
                                + "ledger_transaction_id = gen_random_uuid() where id = ?",
                        payoutId)))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("23514");
        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> jdbcTemplate.update(
                        "update vendor_payout set status = 'SUBMITTED', submitted_at = now(), "
                                + "provider_reference = 'UTR-EARLY' where id = ?",
                        payoutId)))
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo("23514");
    }

    private Fixture fixture() {
        Society society = onboarding.onboard(new CreateSocietyRequest(
                "Payout Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MANUAL"));
        inTenant(society.getId(), () -> jdbcTemplate.update(
                "insert into accounting_period(tenant_id, starts_on, ends_on) values (?, '2026-04-01', '2027-03-31')",
                society.getId()));
        UUID vendor = inTenant(society.getId(), () ->
                VendorTestData.vendorWithBankAccount(jdbcTemplate, society.getId(), "vendor-42"));
        vendors.put(society.getId(), vendor);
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
                "insert into society_membership (id, tenant_id, identity_id, display_name, membership_type, status, "
                        + "authorization_version) values (?, ?, ?, 'Test Member', 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(),
                tenantId,
                userId));
        return userId;
    }

    private String firebaseUid(UUID userId) {
        return "payout-it-" + userId;
    }

    private JsonNode request(UUID tenantId, UUID makerId, String key) throws Exception {
        return request(tenantId, makerId, key, "2026-11-23");
    }

    private JsonNode request(UUID tenantId, UUID makerId, String key, String payoutDate) throws Exception {
        String response = mockMvc.perform(post("/api/v1/payouts")
                        .with(actor(tenantId, makerId, "TREASURER"))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody(tenantId, payoutDate)))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return jsonMapper.readTree(response);
    }

    private void approve(Fixture fixture, UUID payoutId, String key) throws Exception {
        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", key)
                        .header("If-Match", version(fixture.tenant(), payoutId)))
                .andExpect(status().isOk());
    }

    /** Requests, approves, and submits a payout, leaving it awaiting provider confirmation. */
    private UUID submitted(Fixture fixture, String key) throws Exception {
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), key).get("id"));
        approve(fixture, payoutId, key + "-approve");
        mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", key + "-execute")
                        .header("If-Match", version(fixture.tenant(), payoutId)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("SUBMITTED"));
        return payoutId;
    }

    private String requestBody(UUID tenantId, String payoutDate) {
        return """
                {
                  "vendorId": "%s",
                  "payoutDate": "%s",
                  "baseAmountMinor": 100000,
                  "gstInputTaxMinor": 18000,
                  "tdsWithheldMinor": 2000
                }
                """.formatted(vendors.get(tenantId), payoutDate);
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

    private long periodId(UUID tenantId) {
        return inTenant(tenantId, () -> jdbcTemplate.queryForObject(
                "select id from accounting_period where starts_on = '2026-04-01'", Long.class));
    }

    private void assertPostingPeriodConflict(Fixture fixture, PostingPeriod period) {
        assertThatThrownBy(() -> inTenant(fixture.tenant(), () -> {
                    payoutLedger.post(payout(fixture, UUID.randomUUID().toString()), period, fixture.maker().toString());
                    return null;
                }))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessage("No open accounting period contains the payout date");
    }

    private VendorPayout payout(Fixture fixture, String idempotencyKey) {
        return VendorPayout.request(
                UUID.randomUUID(),
                fixture.tenant(),
                vendors.get(fixture.tenant()),
                "vendor-42",
                LocalDate.parse("2026-11-23"),
                100_000,
                18_000,
                2_000,
                fixture.maker(),
                idempotencyKey,
                Instant.now());
    }

    private void assertConfirmationWasNotRecorded(UUID tenantId, UUID payoutId) {
        assertThat(count(tenantId, "vendor_payout", "id = '" + payoutId + "' and status = 'SUBMITTED'"))
                .isEqualTo(1);
        assertThat(count(tenantId, "ledger_transaction", "source_ref = '" + payoutId + "'"))
                .isZero();
        assertThat(count(tenantId, "payout_action", "payout_id = '" + payoutId + "' and action = 'EXECUTED'"))
                .isZero();
        assertThat(count(tenantId, "outbox", "payload ->> 'payoutId' = '" + payoutId + "' "
                        + "and event_type = 'treasury.payout.executed'"))
                .isZero();
    }

    private void assertSubmissionPeriodConflict(Fixture fixture, String key, String payoutDate) throws Exception {
        UUID payoutId = uuid(request(fixture.tenant(), fixture.maker(), key, payoutDate).get("id"));
        approve(fixture, payoutId, "approve-" + key);

        mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", "execute-" + key)
                        .header("If-Match", version(fixture.tenant(), payoutId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-PAYOUT"))
                .andExpect(jsonPath("$.detail").value("No open accounting period contains the payout date"));

        assertThat(count(fixture.tenant(), "vendor_payout", "id = '" + payoutId + "' and status = 'APPROVED'"))
                .isEqualTo(1);
        assertThat(count(fixture.tenant(), "outbox", "payload ->> 'payoutId' = '" + payoutId + "' "
                        + "and event_type = 'treasury.payout.submitted'"))
                .isZero();
    }

    /** Sets a state directly, skipping the triggers that would demand a real, finished and confirmed period. */
    private void ownerUpdate(String sql, UUID tenantId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                Statement session = connection.createStatement();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            session.execute("set session_replication_role = replica");
            statement.setObject(1, tenantId);
            statement.executeUpdate();
        }
    }

    /** The payout's current version for If-Match, or 0 when this society cannot see it. */
    private String version(UUID tenantId, UUID payoutId) {
        return Long.toString(inTenant(tenantId, () -> jdbcTemplate.queryForList(
                        "select version from vendor_payout where id = ?", Long.class, payoutId))
                .stream().findFirst().orElse(0L));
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
