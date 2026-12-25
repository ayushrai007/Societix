package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.domain.AccountingCalendar;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-109 acceptance tests: manual vouchers with types, number series and maker-checker. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LedgerVoucherIT {

    private static final String VOUCHERS = "/api/v1/ledger/vouchers";
    private static final LocalDate TODAY = AccountingCalendar.today(Clock.systemUTC());
    private static final LocalDate THIS_YEAR = AccountingCalendar.financialYearStart(TODAY);
    private static final LocalDate LAST_YEAR = THIS_YEAR.minusYears(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper jsonMapper;
    @Autowired PostgreSQLContainer postgres;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SocietyOnboardingService onboarding;

    /** AC 1: a voucher starts as a draft and posts only when a different user approves it. */
    @Test
    void aDraftIsPostedOnlyWhenADifferentUserApprovesIt() throws Exception {
        Fixture f = fixture();
        String body = voucher("JOURNAL", TODAY, "Bank charges for December", 2500);
        JsonNode draft = read(create(f, body, "bank-charges")
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.voucherNumber").doesNotExist())
                .andExpect(jsonPath("$.lines.length()").value(2)));
        UUID id = uuid(draft);
        assertThat(count(f.society, "ledger_transaction", "true")).isZero();
        create(f, body, "bank-charges")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(id.toString()));
        assertThat(count(f.society, "ledger_voucher", "true")).isEqualTo(1);

        approve(f, id, f.treasurer, "TREASURER", "self")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("A different user must approve the voucher"));
        for (String role : List.of("OWNER", "AUDITOR", "GUARD")) {
            approve(f, id, f.checker, role, "role-" + role).andExpect(status().isForbidden());
        }
        create(f, body, "by-secretary", f.checker, "SECRETARY").andExpect(status().isForbidden());

        String number = "JV/" + THIS_YEAR.getYear() + "-" + "%02d".formatted((THIS_YEAR.getYear() + 1) % 100) + "/0001";
        approve(f, id, f.checker, "COMMITTEE_MEMBER", "approve")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("POSTED"))
                .andExpect(jsonPath("$.voucherNumber").value(number))
                .andExpect(jsonPath("$.checkerId").value(f.checker.toString()));
        approve(f, id, f.checker, "COMMITTEE_MEMBER", "approve")
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        approve(f, id, f.other, "SECRETARY", "approve-again")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-ACCOUNTING-PERIOD"));

        assertThat(text(f.society, "select voucher_type || ':' || voucher_number || ':' || voucher_financial_year "
                        + "|| ':' || source_type || ':' || txn_date from ledger_transaction"))
                .isEqualTo("JOURNAL:" + number + ":" + THIS_YEAR + ":VOUCHER:" + TODAY);
        assertThat(count(f.society, "ledger_entry", "debit_minor = 2500")).isEqualTo(1);
        assertThat(count(f.society, "ledger_entry", "credit_minor = 2500")).isEqualTo(1);
        assertThat(count(f.society, "audit_log", "action = 'LEDGER_POSTED'")).isEqualTo(1);

        get(f, VOUCHERS + "?status=POSTED").andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false));
        get(f, VOUCHERS + "?status=DRAFT").andExpect(jsonPath("$.items.length()").value(0));
    }

    /**
     * Product decision on #73: an ACCOUNTANT drafts a manual voucher and reads it, but never approves
     * or rejects one (SOC-51); a TREASURER or SECRETARY approves it, and the maker never does.
     */
    @Test
    void anAccountantDraftsAVoucherThatOnlyACheckerApproves() throws Exception {
        Fixture f = fixture();
        UUID accountant = member(f.society);
        RequestPostProcessor asAccountant = actor(f.society, accountant, "ACCOUNTANT");
        UUID first = uuid(read(create(f, voucher("JOURNAL", TODAY, "Bank charges by the accountant", 2500),
                        "accountant-1", accountant, "ACCOUNTANT")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.makerId").value(accountant.toString()))));
        UUID second = uuid(read(create(f, voucher("PAYMENT", TODAY, "Petty cash by the accountant", 900),
                        "accountant-2", accountant, "ACCOUNTANT")
                .andExpect(status().isCreated())));
        UUID byTreasurer = draft(f, "JOURNAL", TODAY, "treasurer-draft");

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(VOUCHERS + "/" + first)
                        .with(asAccountant))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.narration").value("Bank charges by the accountant"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(VOUCHERS + "?status=DRAFT")
                        .with(asAccountant))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3));

        for (UUID id : List.of(first, second, byTreasurer)) {
            approve(f, id, accountant, "ACCOUNTANT", "accountant-approve-" + id).andExpect(status().isForbidden());
            mvc.perform(post(VOUCHERS + "/" + id + "/reject").with(asAccountant)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"no\"}"))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(post(VOUCHERS + "/" + first + "/reversal").with(asAccountant)
                        .header("Idempotency-Key", "accountant-reversal").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"date\":\"" + TODAY + "\"}"))
                .andExpect(status().isForbidden());
        approve(f, first, accountant, "TREASURER", "maker-as-treasurer")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("A different user must approve the voucher"));
        assertThat(count(f.society, "ledger_transaction", "true")).isZero();

        approve(f, first, f.treasurer, "TREASURER", "treasurer-approves")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("POSTED"))
                .andExpect(jsonPath("$.checkerId").value(f.treasurer.toString()));
        approve(f, second, f.checker, "SECRETARY", "secretary-approves")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("POSTED"))
                .andExpect(jsonPath("$.checkerId").value(f.checker.toString()));
        assertThat(count(f.society, "ledger_voucher", "status = 'POSTED' and maker_id = '" + accountant + "'"))
                .isEqualTo(2);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(VOUCHERS + "/" + second)
                        .with(asAccountant))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("POSTED"));
    }

    /** AC 2: numbers run per society, type and financial year, without gaps or repeats. */
    @Test
    void numbersAreUniquePerTypeAndFinancialYear() throws Exception {
        Fixture f = fixture();
        addLastYear(f.society);
        String year = THIS_YEAR.getYear() + "-" + "%02d".formatted((THIS_YEAR.getYear() + 1) % 100);
        String lastYear = LAST_YEAR.getYear() + "-" + "%02d".formatted((LAST_YEAR.getYear() + 1) % 100);
        assertThat(posted(f, "JOURNAL", TODAY, "j1")).isEqualTo("JV/" + year + "/0001");
        assertThat(posted(f, "PAYMENT", TODAY, "p1")).isEqualTo("PV/" + year + "/0001");
        assertThat(posted(f, "JOURNAL", TODAY, "j2")).isEqualTo("JV/" + year + "/0002");
        assertThat(posted(f, "JOURNAL", LAST_YEAR.plusDays(10), "old")).isEqualTo("JV/" + lastYear + "/0001");
        assertThat(posted(fixture(), "JOURNAL", TODAY, "other-society")).isEqualTo("JV/" + year + "/0001");

        // Approvals at the same moment take different numbers.
        UUID first = draft(f, "RECEIPT", TODAY, "r1");
        UUID second = draft(f, "RECEIPT", TODAY, "r2");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit((Callable<Integer>) () -> approve(f, first, f.checker, "COMMITTEE_MEMBER", "ra")
                    .andReturn().getResponse().getStatus());
            var b = executor.submit((Callable<Integer>) () -> approve(f, second, f.other, "SECRETARY", "rb")
                    .andReturn().getResponse().getStatus());
            assertThat(List.of(a.get(), b.get())).containsExactly(200, 200);
        }
        assertThat(inSociety(f.society, () -> jdbc.queryForList("select voucher_number from ledger_voucher "
                        + "where voucher_type = 'RECEIPT' order by voucher_number", String.class)))
                .containsExactly("RV/" + year + "/0001", "RV/" + year + "/0002");

        // The database refuses a repeated number even without the service.
        assertThatThrownBy(() -> inSociety(f.society, () -> jdbc.update(
                        "insert into ledger_transaction(tenant_id, txn_date, description, source_type, source_ref, "
                                + "idempotency_key, period_id, posted_by, voucher_type, voucher_financial_year, "
                                + "voucher_number) select tenant_id, txn_date, 'copy', 'TEST', 'copy', 'copy', period_id, "
                                + "'test', voucher_type, voucher_financial_year, voucher_number from ledger_transaction "
                                + "where voucher_number = ?", "JV/" + year + "/0001")))
                .hasMessageContaining("ledger_transaction_voucher_number_unique");
    }

    /** Review of #73: a rejected reversal draft stays in history and frees the voucher for a corrected one. */
    @Test
    void aRejectedReversalDraftCanBeReplaced() throws Exception {
        Fixture f = fixture();
        UUID original = draft(f, "JOURNAL", TODAY, "replace-original");
        approve(f, original, f.checker, "COMMITTEE_MEMBER", "replace-approve-original").andExpect(status().isOk());
        UUID wrong = uuid(read(reverse(f, original, "replace-wrong").andExpect(status().isCreated())));
        mvc.perform(post(VOUCHERS + "/" + wrong + "/reject").with(actor(f.society, f.treasurer, "TREASURER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Wrong date\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        get(f, VOUCHERS + "/" + original).andExpect(jsonPath("$.reversedByVoucherId").doesNotExist());

        UUID corrected = uuid(read(reverse(f, original, "replace-corrected")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.reversesVoucherId").value(original.toString()))));
        reverse(f, original, "replace-third")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The voucher already has a reversing voucher"));
        approve(f, corrected, f.checker, "COMMITTEE_MEMBER", "replace-approve-corrected").andExpect(status().isOk());
        get(f, VOUCHERS + "/" + original).andExpect(jsonPath("$.reversedByVoucherId").value(corrected.toString()));
        assertThat(count(f.society, "ledger_voucher", "reverses_voucher_id = '" + original + "'"))
                .as("the rejected attempt is kept").isEqualTo(2);
        reverse(f, original, "replace-after-post").andExpect(status().isConflict());
    }

    /** AC 3: a voucher is never deleted; a posted voucher is corrected by a reversing voucher. */
    @Test
    void aVoucherIsNeverDeletedAndIsCorrectedByAReversal() throws Exception {
        Fixture f = fixture();
        UUID original = draft(f, "JOURNAL", TODAY, "to-reverse");
        approve(f, original, f.checker, "COMMITTEE_MEMBER", "approve-original").andExpect(status().isOk());

        reverse(f, UUID.randomUUID(), "missing").andExpect(status().isNotFound());
        UUID draftOnly = draft(f, "JOURNAL", TODAY, "draft-only");
        reverse(f, draftOnly, "reverse-draft")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Only a posted voucher can be reversed"));

        JsonNode reversal = read(reverse(f, original, "reverse")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.reversesVoucherId").value(original.toString()))
                .andExpect(jsonPath("$.lines[0].creditMinor").value(1000))
                .andExpect(jsonPath("$.lines[1].debitMinor").value(1000)));
        reverse(f, original, "reverse-twice")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The voucher already has a reversing voucher"));
        UUID reversalId = uuid(reversal);
        JsonNode posted = read(approve(f, reversalId, f.checker, "COMMITTEE_MEMBER", "approve-reversal")
                .andExpect(status().isOk()));
        assertThat(text(f.society, "select reverses_txn::text from ledger_transaction where id = '"
                        + posted.get("ledgerTransactionId").asText() + "'"))
                .isEqualTo(text(f.society, "select ledger_transaction_id::text from ledger_voucher where id = '"
                        + original + "'"));
        get(f, VOUCHERS + "/" + original)
                .andExpect(jsonPath("$.reversedByVoucherId").value(reversalId.toString()));
        reverse(f, reversalId, "reverse-reversal").andExpect(status().isConflict());
        assertThat(count(f.society, "ledger_entry", "true")).isEqualTo(4);

        // A draft that should not post is rejected, never deleted.
        mvc.perform(post(VOUCHERS + "/" + draftOnly + "/reject").with(actor(f.society, f.treasurer, "TREASURER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Entered twice\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        approve(f, draftOnly, f.checker, "COMMITTEE_MEMBER", "approve-rejected").andExpect(status().isConflict());

        for (String sql : List.of(
                "delete from ledger_voucher where id = '" + original + "'",
                "delete from ledger_voucher_line where voucher_id = '" + original + "'",
                "update ledger_voucher set narration = 'changed' where id = '" + original + "'",
                "update ledger_voucher set status = 'DRAFT' where id = '" + draftOnly + "'")) {
            assertThatThrownBy(() -> inSociety(f.society, () -> jdbc.update(sql))).as(sql).isNotNull();
        }
        // Even the owner, who has every privilege, cannot delete a voucher or add a line to a posted one.
        assertThatThrownBy(() -> asOwner("delete from ledger_voucher where id = '" + original + "'"))
                .hasMessageContaining("a voucher is never deleted");
        assertThatThrownBy(() -> asOwner("insert into ledger_voucher_line(tenant_id, voucher_id, line_number, "
                        + "account_id, debit_minor, credit_minor) select tenant_id, voucher_id, 9, account_id, 1, 0 "
                        + "from ledger_voucher_line where voucher_id = '" + original + "' limit 1"))
                .hasMessageContaining("voucher lines are written only with their draft");
    }

    /** AC 4: approval posts only into a period that accepts the voucher, under SOC-100's rules. */
    @Test
    void postingFollowsTheAccountingPeriodRules() throws Exception {
        Fixture f = fixture();
        UUID uncovered = draft(f, "JOURNAL", THIS_YEAR.minusYears(5), "uncovered");
        approve(f, uncovered, f.checker, "COMMITTEE_MEMBER", "approve-uncovered")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("No accounting period covers the posting date"));

        addLastYear(f.society);
        long april = inSociety(f.society, () -> jdbc.queryForObject(
                "select id from accounting_period order by starts_on limit 1", Long.class));
        step(f, april, "start-close", f.treasurer, "TREASURER");
        UUID closing = draft(f, "JOURNAL", LAST_YEAR, "closing");
        approve(f, closing, f.checker, "COMMITTEE_MEMBER", "approve-closing")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The accounting period is closing and accepts only adjustments"));
        step(f, april, "confirm-close", f.checker, "SECRETARY");
        approve(f, closing, f.checker, "COMMITTEE_MEMBER", "approve-closed")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The accounting period is closed"));

        get(f, VOUCHERS + "/" + closing).andExpect(jsonPath("$.status").value("DRAFT"));
        assertThat(count(f.society, "ledger_transaction", "true")).isZero();
        // A refused approval takes no number.
        String year = LAST_YEAR.getYear() + "-" + "%02d".formatted((LAST_YEAR.getYear() + 1) % 100);
        assertThat(posted(f, "JOURNAL", LAST_YEAR.plusMonths(1), "may")).isEqualTo("JV/" + year + "/0001");
    }

    @Test
    void draftsAreValidated() throws Exception {
        Fixture f = fixture();
        create(f, journal("JOURNAL", TODAY, "Unbalanced", line("5000", 100, 0) + "," + line("1000", 0, 99)), "v1")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-ACCOUNTING-PERIOD"));
        create(f, journal("JOURNAL", TODAY, "Unknown", line("5000", 100, 0) + "," + line("9999", 0, 100)), "v2")
                .andExpect(status().isBadRequest());
        create(f, journal("BOGUS", TODAY, "Type", line("5000", 100, 0) + "," + line("1000", 0, 100)), "v3")
                .andExpect(status().isBadRequest());
        create(f, journal("JOURNAL", TODAY, " ", line("5000", 100, 0) + "," + line("1000", 0, 100)), "v4")
                .andExpect(status().isBadRequest());
        mvc.perform(post(VOUCHERS).with(actor(f.society, f.treasurer, "TREASURER"))
                        .contentType(MediaType.APPLICATION_JSON).content(voucher("JOURNAL", TODAY, "No key", 1)))
                .andExpect(status().isBadRequest());
        assertThat(count(f.society, "ledger_voucher", "true")).isZero();
    }

    /** Mandatory tenancy test: one society cannot read, approve or write another's vouchers. */
    @Test
    void vouchersAreTenantIsolated() throws Exception {
        Fixture a = fixture();
        Fixture b = fixture();
        UUID id = draft(a, "JOURNAL", TODAY, "tenant");
        get(b, VOUCHERS + "/" + id).andExpect(status().isNotFound());
        approve(b, id, b.checker, "COMMITTEE_MEMBER", "cross").andExpect(status().isNotFound());
        reverse(b, id, "cross-reverse").andExpect(status().isNotFound());
        get(b, VOUCHERS).andExpect(jsonPath("$.items.length()").value(0));
        assertThat(count(b.society, "ledger_voucher", "true")).isZero();
        assertThat(count(b.society, "ledger_voucher_line", "true")).isZero();
        assertThat(count(null, "ledger_voucher", "true")).isZero();
        assertThatThrownBy(() -> inSociety(b.society, () -> jdbc.update(
                        "insert into ledger_voucher(id, tenant_id, voucher_type, voucher_date, narration, maker_id) "
                                + "values (gen_random_uuid(), ?, 'JOURNAL', current_date, 'x', gen_random_uuid())",
                        a.society)))
                .rootCause().hasMessageContaining("row-level security");
        assertThatThrownBy(() -> inSociety(b.society, () -> jdbc.update(
                        "insert into ledger_voucher_series(tenant_id, voucher_type, financial_year_start, last_number) "
                                + "values (?, 'JOURNAL', ?, 1)", a.society, THIS_YEAR)))
                .rootCause().hasMessageContaining("row-level security");
        get(a, VOUCHERS + "/" + id).andExpect(status().isOk());
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private record Fixture(UUID society, UUID treasurer, UUID checker, UUID other) {}

    private Fixture fixture() {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                        "Voucher Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MONTHLY"))
                .getId();
        return new Fixture(society, member(society), member(society), member(society));
    }

    private void addLastYear(UUID society) {
        inSociety(society, () -> jdbc.update("insert into accounting_period(tenant_id, starts_on, ends_on, origin) "
                + "select ?, starts_on, ends_on, 'GENERATED' from accounting_period_ranges(?, 'MONTHLY')",
                society, LAST_YEAR));
    }

    private UUID member(UUID society) {
        UUID user = UUID.randomUUID();
        jdbc.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                user, "voucher-it-" + user, new byte[] {1});
        inSociety(society, () -> jdbc.update("insert into society_membership (id, tenant_id, identity_id, "
                        + "membership_type, status, authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(), society, user));
        return user;
    }

    private static RequestPostProcessor actor(UUID society, UUID user, String role) {
        return jwt().jwt(token -> token
                        .subject("voucher-it-" + user)
                        .claim("tenantId", society.toString())
                        .claim("userId", user.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private ResultActions create(Fixture f, String body, String key) throws Exception {
        return create(f, body, key, f.treasurer, "TREASURER");
    }

    private ResultActions create(Fixture f, String body, String key, UUID user, String role) throws Exception {
        return mvc.perform(post(VOUCHERS).with(actor(f.society, user, role)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions approve(Fixture f, UUID id, UUID user, String role, String key) throws Exception {
        return mvc.perform(post(VOUCHERS + "/" + id + "/approve").with(actor(f.society, user, role))
                .header("Idempotency-Key", key));
    }

    private ResultActions reverse(Fixture f, UUID id, String key) throws Exception {
        return mvc.perform(post(VOUCHERS + "/" + id + "/reversal").with(actor(f.society, f.treasurer, "TREASURER"))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"date\":\"" + TODAY + "\"}"));
    }

    private ResultActions get(Fixture f, String path) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                .with(actor(f.society, f.other, "AUDITOR")));
    }

    private void step(Fixture f, long period, String step, UUID user, String role) throws Exception {
        mvc.perform(post("/api/v1/accounting-periods/" + period + "/" + step).with(actor(f.society, user, role))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk());
    }

    private UUID draft(Fixture f, String type, LocalDate date, String key) throws Exception {
        return uuid(read(create(f, voucher(type, date, "Voucher " + key, 1000), key).andExpect(status().isCreated())));
    }

    /** Drafts and approves a voucher; returns its number. */
    private String posted(Fixture f, String type, LocalDate date, String key) throws Exception {
        UUID id = draft(f, type, date, key);
        return read(approve(f, id, f.checker, "COMMITTEE_MEMBER", "approve-" + key).andExpect(status().isOk()))
                .get("voucherNumber").asText();
    }

    private JsonNode read(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static UUID uuid(JsonNode node) {
        return UUID.fromString(node.get("id").asText());
    }

    private static String voucher(String type, LocalDate date, String narration, long amount) {
        return journal(type, date, narration, line("5000", amount, 0) + "," + line("1000", 0, amount));
    }

    private static String journal(String type, LocalDate date, String narration, String lines) {
        return "{\"type\":\"" + type + "\",\"date\":\"" + date + "\",\"narration\":\"" + narration
                + "\",\"lines\":[" + lines + "]}";
    }

    private static String line(String account, long debit, long credit) {
        return "{\"accountCode\":\"" + account + "\",\"debitMinor\":" + debit + ",\"creditMinor\":" + credit + "}";
    }

    private int count(Object society, String table, String predicate) {
        return inSociety(society, () -> jdbc.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    private String text(UUID society, String sql) {
        return inSociety(society, () -> jdbc.queryForObject(sql, String.class));
    }

    private <T> T inSociety(Object society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class,
                    society == null ? "" : society.toString());
            return work.get();
        });
    }

    private void asOwner(String statement) throws SQLException {
        try (Connection owner = DriverManager.getConnection(
                        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var sql = owner.createStatement()) {
            sql.execute(statement);
        }
    }
}
