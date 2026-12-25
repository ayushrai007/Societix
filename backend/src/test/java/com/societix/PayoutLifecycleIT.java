package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.outbox.EventTypeRegistry;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.VendorPayout;
import com.societix.treasury.internal.PayoutService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-111 acceptance tests: the end of the payout lifecycle and the payment aggregator's side. */
@SpringBootTest(properties = {
    "societix.outbox.poller.enabled=false",
    "societix.payouts.test-provider.webhook-secret=" + PayoutLifecycleIT.SECRET
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PayoutLifecycleIT {

    static final String SECRET = "test-provider-secret-0123456789";
    private static final String WEBHOOK = "/webhooks/payouts/test";
    private static final LocalDate YEAR =
            AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC())).minusYears(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper jsonMapper;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SocietyOnboardingService onboarding;
    @Autowired PayoutService payouts;
    @Autowired EventTypeRegistry registry;
    @Autowired List<OutboxEventHandler> handlers;
    @Autowired List<DueWorkJob> jobs;

    /** AC 1: list with a status filter and cursor, and detail with history, for treasurer, committee and auditor. */
    @Test
    void payoutsAreListedAndShownWithTheirHistory() throws Exception {
        Fixture f = fixture();
        VendorPayout first = requested(f, "list-1");
        VendorPayout second = requested(f, "list-2");
        approve(f, second);
        for (String role : List.of("TREASURER", "COMMITTEE_MEMBER", "SECRETARY", "AUDITOR")) {
            mvc.perform(get("/api/v1/payouts?status=REQUESTED").with(actor(f.society, f.reader, role)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].id").value(first.id().toString()));
        }
        JsonNode page = json(mvc.perform(get("/api/v1/payouts?size=1").with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(second.id().toString())));
        mvc.perform(get("/api/v1/payouts?size=1&cursor=" + page.get("nextCursor").asText())
                        .with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(jsonPath("$.items[0].id").value(first.id().toString()))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
        mvc.perform(get("/api/v1/payouts/" + second.id()).with(actor(f.society, f.reader, "COMMITTEE_MEMBER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payout.status").value("APPROVED"))
                .andExpect(jsonPath("$.history[0].action").value("REQUESTED"))
                .andExpect(jsonPath("$.history[1].action").value("APPROVED"))
                .andExpect(jsonPath("$.closure").doesNotExist());
        mvc.perform(get("/api/v1/payouts").with(actor(f.society, f.reader, "OWNER"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/payouts?cursor=nope").with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(status().isBadRequest());
        Fixture other = fixture();
        mvc.perform(get("/api/v1/payouts/" + first.id()).with(actor(other.society, other.reader, "AUDITOR")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/payouts").with(actor(other.society, other.reader, "AUDITOR")))
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    /** AC 2: a checker rejects with a reason; the maker cancels before approval. */
    @Test
    void aCheckerRejectsWithAReasonAndTheMakerCancelsBeforeApproval() throws Exception {
        Fixture f = fixture();
        VendorPayout toReject = requested(f, "reject");
        close(f, toReject, "reject", f.treasurer, "COMMITTEE_MEMBER", "{\"reason\":\"Duplicate invoice\"}", "own-reject")
                .andExpect(status().isConflict());
        close(f, toReject, "reject", f.checker, "COMMITTEE_MEMBER", "{}", "no-reason").andExpect(status().isBadRequest());
        close(f, toReject, "reject", f.checker, "TREASURER", "{\"reason\":\"x\"}", "role").andExpect(status().isForbidden());
        close(f, toReject, "reject", f.checker, "COMMITTEE_MEMBER", "{\"reason\":\"Duplicate invoice\"}", "rejected")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        // The same request again, at the version it named, replays the first answer.
        mvc.perform(post("/api/v1/payouts/" + toReject.id() + "/reject").with(actor(f.society, f.checker, "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "rejected").header("If-Match", "\"" + toReject.version() + "\"")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Duplicate invoice\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        mvc.perform(get("/api/v1/payouts/" + toReject.id()).with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(jsonPath("$.closure.reason").value("Duplicate invoice"))
                .andExpect(jsonPath("$.closure.closedBy").value(f.checker.toString()))
                .andExpect(jsonPath("$.history[1].action").value("REJECTED"));
        assertThat(count(f, "audit_log", "action = 'PAYOUT_REJECTED'")).isEqualTo(1);
        assertThat(count(f, "outbox", "event_type = 'treasury.payout.rejected'")).isEqualTo(1);

        VendorPayout toCancel = requested(f, "cancel");
        close(f, toCancel, "cancel", f.other, "TREASURER", null, "not-maker").andExpect(status().isConflict());
        close(f, toCancel, "cancel", f.treasurer, "TREASURER", null, "cancelled")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        VendorPayout approved = approve(f, requested(f, "approved"));
        close(f, approved, "cancel", f.treasurer, "TREASURER", null, "too-late").andExpect(status().isConflict());
        // A closed payout cannot move again, even in SQL.
        assertThat(inSociety(f.society, () -> {
            try {
                jdbc.update("update vendor_payout set status = 'REQUESTED' where id = ?", toCancel.id());
                return false;
            } catch (RuntimeException expected) {
                return true;
            }
        })).isTrue();
    }

    /** AC 3: callbacks are stored once per (provider, merchant ref, event id); a replay is a no-op. */
    @Test
    void providerCallbacksAreStoredOnceAndReplaysChangeNothing() throws Exception {
        Fixture f = fixture();
        VendorPayout payout = submitted(f, "callback");
        String body = event("evt-1", "PAYOUT_SUCCESS", payout.id(), "UTR123", payout.netAmountMinor(), null);
        callback(body, sign(body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("APPLIED"))
                .andExpect(jsonPath("$.replay").value(false));
        int entries = count(f, "ledger_entry", "true");
        callback(body, sign(body)).andExpect(status().isOk()).andExpect(jsonPath("$.replay").value(true));
        assertThat(count(f, "ledger_entry", "true")).isEqualTo(entries);
        assertThat(count(f, "payout_provider_event", "true")).isEqualTo(1);
        assertThat(statusOf(f, payout)).isEqualTo("EXECUTED");

        String changed = event("evt-1", "PAYOUT_SUCCESS", payout.id(), "UTR999", payout.netAmountMinor(), null);
        callback(changed, sign(changed)).andExpect(status().isConflict());
        callback(body, "sha256=00").andExpect(status().isUnauthorized());
        callback(body, null).andExpect(status().isUnauthorized());
        mvc.perform(post("/webhooks/payouts/razorpay").contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Societix-Payout-Signature", sign(body))).andExpect(status().isNotFound());
        String unknown = event("evt-2", "PAYOUT_SUCCESS", UUID.randomUUID(), "UTR1", 1, null);
        callback(unknown, sign(unknown)).andExpect(status().isNotFound());
        // A wrong amount is refused once and stored, so a redelivery stays a no-op.
        VendorPayout other = submitted(f, "wrong-amount");
        String wrong = event("evt-3", "PAYOUT_SUCCESS", other.id(), "UTR555", 1, null);
        callback(wrong, sign(wrong)).andExpect(jsonPath("$.outcome").value("REFUSED"));
        callback(wrong, sign(wrong)).andExpect(jsonPath("$.replay").value(true));
        assertThat(statusOf(f, other)).isEqualTo("SUBMITTED");
    }

    /**
     * Review of #75: an amount beyond the signed 64-bit range is refused before conversion. This one
     * is the payout's amount plus 2^64, which a plain asLong() would truncate to the right amount.
     */
    @Test
    void anOutOfRangeCallbackAmountIsRefusedAndChangesNothing() throws Exception {
        Fixture f = fixture();
        VendorPayout payout = submitted(f, "huge-amount");
        java.math.BigInteger huge = java.math.BigInteger.valueOf(payout.netAmountMinor())
                .add(java.math.BigInteger.ONE.shiftLeft(64));
        assertThat(huge.longValue()).as("truncates to the payout's amount").isEqualTo(payout.netAmountMinor());
        int entries = count(f, "ledger_entry", "true");
        int events = count(f, "payout_provider_event", "true");

        String body = event("evt-huge", "PAYOUT_SUCCESS", payout.id(), "UTR777", huge, null);
        callback(body, sign(body)).andExpect(status().isBadRequest());

        assertThat(statusOf(f, payout)).isEqualTo("SUBMITTED");
        assertThat(count(f, "ledger_entry", "true")).isEqualTo(entries);
        assertThat(count(f, "payout_provider_event", "true")).isEqualTo(events);
    }

    /** AC 2: FAILED and RETURNED post reversal journals where a journal was posted. */
    @Test
    void failuresAndReturnsReverseThePostedJournal() throws Exception {
        Fixture f = fixture();
        VendorPayout beforeExecution = submitted(f, "fail-early");
        String failed = event("f-1", "PAYOUT_FAILED", beforeExecution.id(), null, null, "Beneficiary account closed");
        callback(failed, sign(failed)).andExpect(jsonPath("$.outcome").value("APPLIED"));
        assertThat(statusOf(f, beforeExecution)).isEqualTo("FAILED");
        assertThat(text(f, "select coalesce(reversal_transaction_id::text, 'none') from vendor_payout where id = '"
                + beforeExecution.id() + "'")).isEqualTo("none");

        VendorPayout returned = executed(f, "returned");
        String back = event("r-1", "PAYOUT_RETURNED", returned.id(), null, null, "Returned by the bank");
        callback(back, sign(back)).andExpect(jsonPath("$.outcome").value("APPLIED"));
        assertThat(statusOf(f, returned)).isEqualTo("RETURNED");
        String reversal = text(f, "select reversal_transaction_id::text from vendor_payout where id = '" + returned.id() + "'");
        assertThat(text(f, "select reverses_txn::text from ledger_transaction where id = '" + reversal + "'"))
                .isEqualTo(text(f, "select ledger_transaction_id::text from vendor_payout where id = '" + returned.id() + "'"));
        // The bank account is back where it was before the payout.
        assertThat(text(f, "select coalesce(sum(e.debit_minor - e.credit_minor), 0)::text from ledger_entry e "
                + "join ledger_account a on a.tenant_id = e.tenant_id and a.id = e.account_id where a.code = '1000'"))
                .isEqualTo("0");

        VendorPayout lateFailure = executed(f, "late-fail");
        String late = event("f-2", "PAYOUT_FAILED", lateFailure.id(), null, null, "Reversed by the bank");
        callback(late, sign(late)).andExpect(jsonPath("$.outcome").value("APPLIED"));
        assertThat(statusOf(f, lateFailure)).isEqualTo("FAILED");
        assertThat(count(f, "ledger_transaction", "source_type = 'VENDOR_PAYOUT_REVERSAL'")).isEqualTo(2);
        mvc.perform(get("/api/v1/payouts/" + lateFailure.id()).with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(jsonPath("$.closure.reason").value("Reversed by the bank"))
                .andExpect(jsonPath("$.closure.closedBy").doesNotExist())
                .andExpect(jsonPath("$.closure.reversalTransactionId").exists());

        // A return before execution does not fit and is refused.
        VendorPayout notExecuted = submitted(f, "early-return");
        String early = event("r-2", "PAYOUT_RETURNED", notExecuted.id(), null, null, "x");
        callback(early, sign(early)).andExpect(jsonPath("$.outcome").value("REFUSED"));
    }

    /** AC 4: a success for a payout in a closed period opens a reconciliation case instead of failing. */
    @Test
    void aSuccessInAClosedPeriodOpensAReconciliationCase() throws Exception {
        Fixture f = fixture();
        VendorPayout payout = submitted(f, "closed");
        long april = inSociety(f.society, () -> jdbc.queryForObject(
                "select id from accounting_period order by starts_on limit 1", Long.class));
        step(f, april, "start-close", f.treasurer, "TREASURER");
        step(f, april, "confirm-close", f.checker, "SECRETARY");
        String body = event("late-1", "PAYOUT_SUCCESS", payout.id(), "UTR777", payout.netAmountMinor(), null);
        callback(body, sign(body)).andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("RECONCILIATION"));
        callback(body, sign(body)).andExpect(jsonPath("$.replay").value(true));
        assertThat(statusOf(f, payout)).isEqualTo("SUBMITTED");
        assertThat(count(f, "payout_reconciliation_case", "status = 'OPEN'")).isEqualTo(1);
        mvc.perform(get("/api/v1/payouts/" + payout.id()).with(actor(f.society, f.reader, "TREASURER")))
                .andExpect(jsonPath("$.reconciliationCases[0].providerReference").value("UTR777"))
                .andExpect(jsonPath("$.reconciliationCases[0].amountMinor").value(payout.netAmountMinor()))
                .andExpect(jsonPath("$.history[?(@.action == 'RECONCILIATION_OPENED')]").exists());
    }

    /** AC 5: submitted has a consumer, and the replay job hands off submitted payouts that never reached it. */
    @Test
    void submittedPayoutsReachTheProviderOnceAndAreReplayed() throws Exception {
        assertThat(registry.find("treasury.payout.submitted").orElseThrow().delivery().name()).isEqualTo("CONSUMED");
        for (String type : List.of("rejected", "cancelled", "failed", "returned", "requested", "approved", "executed")) {
            assertThat(registry.find("treasury.payout." + type).orElseThrow().delivery().name()).isEqualTo("AUDIT_ONLY");
        }
        Fixture f = fixture();
        VendorPayout payout = submitted(f, "hand-off");
        OutboxEventHandler handler = handlers.stream()
                .filter(candidate -> candidate.eventType().equals("treasury.payout.submitted")).findFirst().orElseThrow();
        OutboxMessage message = new OutboxMessage(UUID.randomUUID(), f.society, "treasury.payout.submitted",
                jsonMapper.createObjectNode().put("payoutId", payout.id().toString()), Instant.now());
        inSociety(f.society, () -> {
            handler.handle(message);
            handler.handle(message);
            return null;
        });
        assertThat(count(f, "payout_provider_submission", "true")).isEqualTo(1);
        assertThat(count(f, "payout_action", "action = 'HANDED_TO_PROVIDER'")).isEqualTo(1);

        // A payout whose event never reached the consumer, for example because it was parked.
        VendorPayout parked = submitted(f, "parked");
        DueWorkJob replay = jobs.stream().filter(job -> job.jobKey().equals("treasury.payout-hand-off-replay"))
                .findFirst().orElseThrow();
        replay.runDueWork();
        replay.runDueWork();
        assertThat(count(f, "payout_provider_submission", "payout_id = '" + parked.id() + "'")).isEqualTo(1);
        assertThat(count(f, "payout_provider_submission", "true")).isEqualTo(2);
    }

    /** Mandatory tenancy test for the three new tables. */
    @Test
    void providerTablesAreTenantIsolated() throws Exception {
        Fixture a = fixture();
        Fixture b = fixture();
        VendorPayout payout = submitted(a, "tenancy");
        String body = event("t-1", "PAYOUT_SUCCESS", payout.id(), "UTR-T", payout.netAmountMinor(), null);
        callback(body, sign(body)).andExpect(jsonPath("$.outcome").value("APPLIED"));
        for (String table : List.of("payout_provider_event", "payout_reconciliation_case", "payout_provider_submission")) {
            assertThat(count(b, table, "true")).as(table).isZero();
        }
        assertThat(count(a, "payout_provider_event", "true")).isEqualTo(1);
        assertThat(inSociety(b.society, () -> {
            try {
                jdbc.update("insert into payout_provider_submission(tenant_id, payout_id, provider, provider_payout_id) "
                        + "values (?, ?, 'test', 'x')", a.society, payout.id());
                return false;
            } catch (RuntimeException expected) {
                return true;
            }
        })).isTrue();
    }

    // ---- helpers ---------------------------------------------------------------------------------

    /**
     * Product decision on #75: an ACCOUNTANT cancels a payout they requested while it is still
     * {@code REQUESTED}, but not another user's payout or one already approved, and never rejects one.
     */
    @Test
    void anAccountantCancelsOnlyTheirOwnRequestedPayout() throws Exception {
        Fixture f = fixture();
        UUID accountant = member(f.society);
        VendorPayout own = payouts.request(f.society, accountant, f.vendor, YEAR.plusDays(10), 100_000, 18_000, 2_000,
                "accountant-own");
        VendorPayout ownApproved = approve(f, payouts.request(f.society, accountant, f.vendor, YEAR.plusDays(11),
                100_000, 18_000, 2_000, "accountant-approved"));
        VendorPayout treasurers = requested(f, "treasurers");

        close(f, treasurers, "cancel", accountant, "ACCOUNTANT", null, "accountant-other")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Only the user who requested the payout can cancel it"));
        close(f, ownApproved, "cancel", accountant, "ACCOUNTANT", null, "accountant-too-late")
                .andExpect(status().isConflict());
        close(f, own, "reject", accountant, "ACCOUNTANT", "{\"reason\":\"x\"}", "accountant-reject")
                .andExpect(status().isForbidden());
        close(f, own, "cancel", accountant, "ACCOUNTANT", "{\"reason\":\"Raised twice\"}", "accountant-cancel")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        mvc.perform(get("/api/v1/payouts/" + own.id()).with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(jsonPath("$.closure.closedBy").value(accountant.toString()))
                .andExpect(jsonPath("$.closure.reason").value("Raised twice"));
        for (VendorPayout untouched : List.of(treasurers, ownApproved)) {
            mvc.perform(get("/api/v1/payouts/" + untouched.id()).with(actor(f.society, f.reader, "AUDITOR")))
                    .andExpect(jsonPath("$.payout.status").value(untouched == treasurers ? "REQUESTED" : "APPROVED"));
        }
        close(f, treasurers, "cancel", f.treasurer, "TREASURER", null, "treasurer-own")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    private record Fixture(UUID society, UUID treasurer, UUID checker, UUID other, UUID reader, UUID vendor) {}

    private Fixture fixture() {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                        "Payout Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MONTHLY"))
                .getId();
        inSociety(society, () -> jdbc.update("insert into accounting_period(tenant_id, starts_on, ends_on, origin) "
                + "select ?, starts_on, ends_on, 'GENERATED' from accounting_period_ranges(?, 'MONTHLY')", society, YEAR));
        UUID vendor = inSociety(society, () -> VendorTestData.vendorWithBankAccount(jdbc, society, "Clean Co"));
        return new Fixture(society, member(society), member(society), member(society), member(society), vendor);
    }

    private VendorPayout requested(Fixture f, String key) {
        return payouts.request(f.society, f.treasurer, f.vendor, YEAR.plusDays(10), 100_000, 18_000, 2_000, key);
    }

    private VendorPayout approve(Fixture f, VendorPayout payout) {
        return payouts.approve(f.society, f.checker, payout.id(), payout.version(), payout.idempotencyKey() + "-approve");
    }

    private VendorPayout submitted(Fixture f, String key) {
        VendorPayout approved = approve(f, requested(f, key));
        return payouts.submitForExecution(f.society, f.treasurer, approved.id(), approved.version(), key + "-submit");
    }

    private VendorPayout executed(Fixture f, String key) throws Exception {
        VendorPayout payout = submitted(f, key);
        String body = event(key + "-ok", "PAYOUT_SUCCESS", payout.id(), "UTR-" + key, payout.netAmountMinor(), null);
        callback(body, sign(body)).andExpect(jsonPath("$.outcome").value("APPLIED"));
        return payout;
    }

    private ResultActions close(Fixture f, VendorPayout payout, String action, UUID user, String role, String body,
            String key) throws Exception {
        long version = inSociety(f.society, () -> jdbc.queryForObject(
                "select version from vendor_payout where id = ?", Long.class, payout.id()));
        var request = post("/api/v1/payouts/" + payout.id() + "/" + action).with(actor(f.society, user, role))
                .header("Idempotency-Key", key).header("If-Match", "\"" + version + "\"");
        return mvc.perform(body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void step(Fixture f, long period, String step, UUID user, String role) throws Exception {
        mvc.perform(post("/api/v1/accounting-periods/" + period + "/" + step).with(actor(f.society, user, role))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk());
    }

    private ResultActions callback(String body, String signature) throws Exception {
        var request = post(WEBHOOK).contentType(MediaType.APPLICATION_JSON).content(body);
        return mvc.perform(signature == null ? request : request.header("X-Societix-Payout-Signature", signature));
    }

    private static String event(String id, String type, UUID payout, String reference, Number amount, String reason) {
        StringBuilder json = new StringBuilder("{\"eventId\":\"" + id + "\",\"type\":\"" + type
                + "\",\"merchantRef\":\"" + payout + "\"");
        if (reference != null) {
            json.append(",\"providerReference\":\"").append(reference).append('"');
        }
        if (amount != null) {
            json.append(",\"amountMinor\":").append(amount);
        }
        if (reason != null) {
            json.append(",\"reason\":\"").append(reason).append('"');
        }
        return json.append('}').toString();
    }

    private static String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private String statusOf(Fixture f, VendorPayout payout) {
        return text(f, "select status from vendor_payout where id = '" + payout.id() + "'");
    }

    private UUID member(UUID society) {
        UUID user = UUID.randomUUID();
        jdbc.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                user, "payout-it-" + user, new byte[] {1});
        inSociety(society, () -> jdbc.update("insert into society_membership (id, tenant_id, identity_id, "
                        + "membership_type, status, authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(), society, user));
        return user;
    }

    private static RequestPostProcessor actor(UUID society, UUID user, String role) {
        return jwt().jwt(token -> token
                        .subject("payout-it-" + user)
                        .claim("tenantId", society.toString())
                        .claim("userId", user.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private int count(Fixture f, String table, String predicate) {
        return inSociety(f.society, () -> jdbc.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    private String text(Fixture f, String sql) {
        return inSociety(f.society, () -> jdbc.queryForObject(sql, String.class));
    }

    private <T> T inSociety(UUID society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
