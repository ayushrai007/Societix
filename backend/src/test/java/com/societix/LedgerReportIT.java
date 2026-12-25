package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.JournalLine;
import com.societix.treasury.domain.ProviderPayoutConfirmation;
import com.societix.treasury.internal.LedgerAdjustmentService;
import com.societix.treasury.internal.PayoutService;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.societix.treasury.data.LedgerReportRepository;
import com.societix.treasury.domain.LedgerReports;
import com.societix.treasury.internal.LedgerReportService;
import java.math.BigInteger;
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

/** SOC-110 acceptance tests for the ledger reports that the ledger alone can answer. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LedgerReportIT {

    private static final LocalDate THIS_YEAR =
            AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC()));
    /** 1 April of last financial year, and of the one before; both get their periods in SQL. */
    private static final LocalDate YEAR = THIS_YEAR.minusYears(1);
    private static final LocalDate EARLIER = THIS_YEAR.minusYears(2);
    private static final String YEAR_LABEL = label(YEAR);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper jsonMapper;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SocietyOnboardingService onboarding;
    @Autowired LedgerAdjustmentService adjustments;
    @Autowired PayoutService payouts;
    @Autowired LedgerReportService reportService;
    @MockitoSpyBean LedgerReportRepository reportRepository;
    @Autowired com.societix.treasury.internal.FinancialStatementService statementService;
    @MockitoSpyBean com.societix.treasury.data.FinancialStatementRepository statementRepository;

    /** AC 2: the fiscal-year trial balance gives opening and closing per account, balanced and asOf. */
    @Test
    void fiscalYearTrialBalanceGivesOpeningAndClosingPerAccount() throws Exception {
        Fixture f = ledger();
        read(f, "/api/v1/ledger/trial-balance?financialYear=" + YEAR_LABEL)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.financialYear").value(YEAR_LABEL))
                .andExpect(jsonPath("$.from").value(YEAR.toString()))
                .andExpect(jsonPath("$.to").value(YEAR.plusYears(1).minusDays(1).toString()))
                .andExpect(jsonPath("$.balanced").value(true))
                .andExpect(jsonPath("$.asOf").exists())
                .andExpect(jsonPath("$.accounts[?(@.code == '1000')].openingBalanceMinor").value(99_000))
                .andExpect(jsonPath("$.accounts[?(@.code == '1000')].creditMinor").value(4_000))
                .andExpect(jsonPath("$.accounts[?(@.code == '1000')].closingBalanceMinor").value(95_000))
                .andExpect(jsonPath("$.accounts[?(@.code == '3000')].openingBalanceMinor").value(100_000))
                .andExpect(jsonPath("$.accounts[?(@.code == '3000')].closingBalanceMinor").value(100_000))
                .andExpect(jsonPath("$.accounts[?(@.code == '5000')].openingBalanceMinor").value(1_000))
                .andExpect(jsonPath("$.accounts[?(@.code == '5000')].debitMinor").value(4_000))
                .andExpect(jsonPath("$.accounts[?(@.code == '5000')].closingBalanceMinor").value(5_000))
                .andExpect(jsonPath("$.totalDebitMinor").value(4_000))
                .andExpect(jsonPath("$.totalCreditMinor").value(4_000));
        for (String bad : List.of("2026-28", "2026", "26-27")) {
            read(f, "/api/v1/ledger/trial-balance?financialYear=" + bad).andExpect(status().isBadRequest());
        }
        read(f, "/api/v1/ledger/trial-balance?financialYear=" + YEAR_LABEL + "&from=" + YEAR + "&to=" + YEAR)
                .andExpect(status().isBadRequest());
        read(f, "/api/v1/ledger/trial-balance").andExpect(status().isBadRequest());
        read(f, "/api/v1/ledger/trial-balance?from=" + YEAR + "&to=" + YEAR.plusYears(1).minusDays(1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statement").value("TRIAL_BALANCE"));
    }

    /** AC 3: Income &amp; Expenditure and the balance sheet carry the previous year's figures. */
    @Test
    void statementsShowPreviousYearComparatives() throws Exception {
        Fixture f = ledger();
        String range = "?from=" + YEAR + "&to=" + YEAR.plusYears(1).minusDays(1);
        read(f, "/api/v1/ledger/reports/pnl" + range)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statement").value("INCOME_AND_EXPENDITURE"))
                .andExpect(jsonPath("$.totalExpensesMinor").value(4_000))
                .andExpect(jsonPath("$.previousYear.from").value(EARLIER.toString()))
                .andExpect(jsonPath("$.previousYear.totalExpensesMinor").value(1_000))
                .andExpect(jsonPath("$.previousYear.previousYear").doesNotExist());
        read(f, "/api/v1/ledger/reports/balance-sheet" + range)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalAssetsMinor").value(95_000))
                .andExpect(jsonPath("$.previousYear.totalAssetsMinor").value(99_000))
                .andExpect(jsonPath("$.previousYear.balanced").value(true));
    }

    /** AC 1: the general ledger pages through one account with a running balance. */
    @Test
    void generalLedgerHasARunningBalanceAcrossPages() throws Exception {
        Fixture f = ledger();
        String path = "/api/v1/ledger/reports/general-ledger?accountCode=1000&from=" + YEAR + "&to="
                + YEAR.plusYears(1).minusDays(1) + "&size=2";
        JsonNode first = json(read(f, path)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.account.code").value("1000"))
                .andExpect(jsonPath("$.openingBalanceMinor").value(99_000))
                .andExpect(jsonPath("$.closingBalanceMinor").value(95_000))
                .andExpect(jsonPath("$.lines.length()").value(2))
                .andExpect(jsonPath("$.lines[0].creditMinor").value(1_500))
                .andExpect(jsonPath("$.lines[0].runningBalanceMinor").value(97_500))
                .andExpect(jsonPath("$.lines[1].runningBalanceMinor").value(96_500)));
        String cursor = first.get("nextCursor").asText();
        read(f, path + "&cursor=" + cursor)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lines.length()").value(1))
                .andExpect(jsonPath("$.lines[0].runningBalanceMinor").value(95_000))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
        read(f, path + "&cursor=bad!").andExpect(status().isBadRequest());
        read(f, path.replace("accountCode=1000", "accountCode=9999")).andExpect(status().isBadRequest());
        read(f, path.replace("size=2", "size=0")).andExpect(status().isBadRequest());
    }

    /** AC 1: the bank book reads accounts marked as bank, the day book a day's journals. */
    @Test
    void bankBookAndDayBook() throws Exception {
        Fixture f = ledger();
        String range = "?from=" + YEAR + "&to=" + YEAR.plusYears(1).minusDays(1);
        read(f, "/api/v1/ledger/reports/bank-book" + range)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.book").value("BANK"))
                .andExpect(jsonPath("$.accounts.length()").value(1))
                .andExpect(jsonPath("$.accounts[0].account.code").value("1000"))
                .andExpect(jsonPath("$.accounts[0].lines.length()").value(3))
                .andExpect(jsonPath("$.accounts[0].closingBalanceMinor").value(95_000));
        read(f, "/api/v1/ledger/reports/cash-book" + range)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accounts.length()").value(0));
        read(f, "/api/v1/ledger/reports/bank-book?from=" + EARLIER + "&to=" + YEAR.plusYears(1))
                .andExpect(status().isBadRequest());
        read(f, "/api/v1/ledger/reports/day-book?date=" + YEAR.plusDays(10))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.journals.length()").value(2))
                .andExpect(jsonPath("$.journals[0].lines.length()").value(2))
                .andExpect(jsonPath("$.totalDebitMinor").value(2_500))
                .andExpect(jsonPath("$.totalCreditMinor").value(2_500));
    }

    /** AC 1: TDS payable by section and PAN, and the GST summary, from executed payouts. */
    @Test
    void tdsPayableAndGstSummaryComeFromExecutedPayouts() throws Exception {
        Fixture f = fixture();
        UUID vendor = vendorWithPan(f);
        executedPayout(f, vendor, YEAR.plusDays(20), "tds-1");
        executedPayout(f, vendor, YEAR.plusDays(50), "tds-2");
        String range = "?from=" + YEAR + "&to=" + YEAR.plusYears(1).minusDays(1);
        mvc.perform(get("/api/v1/ledger/reports/tds-payable" + range).with(actor(f.society, f.reader, "TREASURER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lines.length()").value(1))
                .andExpect(jsonPath("$.lines[0].section").value("194C"))
                .andExpect(jsonPath("$.lines[0].pan").value("ABCDE1234F"))
                .andExpect(jsonPath("$.lines[0].payoutCount").value(2))
                .andExpect(jsonPath("$.lines[0].tdsWithheldMinor").value(4_000))
                .andExpect(jsonPath("$.totalTdsWithheldMinor").value(4_000));
        mvc.perform(get("/api/v1/ledger/reports/gst-summary" + range).with(actor(f.society, f.reader, "AUDITOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.months.length()").value(2))
                .andExpect(jsonPath("$.totalInputTaxMinor").value(36_000))
                .andExpect(jsonPath("$.totalOutputTaxMinor").value(0));
        mvc.perform(get("/api/v1/ledger/reports/tds-payable" + range).with(actor(f.society, f.reader, "SECRETARY")))
                .andExpect(status().isForbidden());
    }

    /** Reports are read-only and tenant-scoped, and need a committee or auditor role. */
    @Test
    void reportsAreTenantScopedAndRoleChecked() throws Exception {
        Fixture a = ledger();
        Fixture b = fixture();
        int entries = inSociety(a.society, () -> jdbc.queryForObject("select count(*) from ledger_entry", Integer.class));
        String range = "?from=" + YEAR + "&to=" + YEAR.plusYears(1).minusDays(1);
        read(b, "/api/v1/ledger/reports/general-ledger" + range + "&accountCode=1000")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lines.length()").value(0))
                .andExpect(jsonPath("$.openingBalanceMinor").value(0));
        read(b, "/api/v1/ledger/reports/day-book?date=" + YEAR.plusDays(10))
                .andExpect(jsonPath("$.journals.length()").value(0));
        read(b, "/api/v1/ledger/trial-balance?financialYear=" + YEAR_LABEL)
                .andExpect(jsonPath("$.accounts.length()").value(0));
        for (String path : List.of("/api/v1/ledger/reports/general-ledger" + range + "&accountCode=1000",
                "/api/v1/ledger/reports/bank-book" + range, "/api/v1/ledger/reports/day-book?date=" + YEAR,
                "/api/v1/ledger/reports/gst-summary" + range)) {
            mvc.perform(get(path).with(actor(a.society, a.reader, "OWNER"))).andExpect(status().isForbidden());
        }
        assertThat(inSociety(a.society, () -> jdbc.queryForObject("select count(*) from ledger_entry", Integer.class)))
                .isEqualTo(entries);
    }

    /**
     * Product decision on #74: an ACCOUNTANT reads every ledger report, as they read the financial
     * statements, while residents and guards still get {@code 403}. Reading approves nothing (SOC-51).
     */
    @Test
    void anAccountantReadsEveryLedgerReportAndResidentsAndGuardsReadNone() throws Exception {
        Fixture f = ledger();
        String range = "?from=" + YEAR + "&to=" + YEAR.plusYears(1).minusDays(1);
        List<String> reports = List.of(
                "/api/v1/ledger/reports/general-ledger" + range + "&accountCode=1000",
                "/api/v1/ledger/reports/cash-book" + range,
                "/api/v1/ledger/reports/bank-book" + range,
                "/api/v1/ledger/reports/day-book?date=" + YEAR.plusDays(10),
                "/api/v1/ledger/reports/tds-payable" + range,
                "/api/v1/ledger/reports/gst-summary" + range,
                "/api/v1/ledger/trial-balance?financialYear=" + YEAR_LABEL);
        for (String path : reports) {
            mvc.perform(get(path).with(actor(f.society, f.reader, "ACCOUNTANT")))
                    .andExpect(status().isOk());
            for (String role : List.of("OWNER", "TENANT", "GUARD")) {
                mvc.perform(get(path).with(actor(f.society, f.reader, role))).andExpect(status().isForbidden());
            }
        }
        mvc.perform(get(reports.get(0)).with(actor(f.society, f.reader, "ACCOUNTANT")))
                .andExpect(jsonPath("$.lines.length()").value(3));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    /**
     * Review of #74: a journal posted while a ledger is being read appears in none of its figures.
     * The journal commits right after the opening balance is read, before the lines and the closing
     * movement; one snapshot keeps all three consistent.
     */
    @Test
    void aJournalPostedDuringALedgerReadIsLeftOutOfEveryFigure() throws Exception {
        Fixture f = ledger();
        LocalDate from = YEAR;
        LocalDate to = YEAR.plusYears(1).minusDays(1);
        Mockito.doAnswer(invocation -> {
                    Object opening = invocation.callRealMethod();
                    Thread poster = new Thread(() -> journal(f, YEAR.plusDays(50), "5000", "1000", 700, "during"));
                    poster.start();
                    poster.join();
                    return opening;
                })
                .when(reportRepository)
                .balanceBefore(Mockito.any(), Mockito.any());
        LedgerReports.GeneralLedger ledger;
        try {
            ledger = reportService.generalLedger(f.society(), "1000", from, to, null, 100);
        } finally {
            Mockito.reset(reportRepository);
        }

        BigInteger running = ledger.openingBalanceMinor();
        for (LedgerReports.LedgerLine line : ledger.lines()) {
            running = running.add(line.debitMinor()).subtract(line.creditMinor());
            assertThat(line.runningBalanceMinor()).isEqualTo(running);
        }
        assertThat(ledger.openingBalanceMinor()).isEqualTo(BigInteger.valueOf(99_000));
        assertThat(ledger.lines()).hasSize(3);
        assertThat(ledger.closingBalanceMinor()).as("closing matches the lines").isEqualTo(running);
        assertThat(ledger.closingBalanceMinor()).isEqualTo(BigInteger.valueOf(95_000));
        assertThat(reportService.generalLedger(f.society(), "1000", from, to, null, 100).closingBalanceMinor())
                .as("a later read sees the new journal")
                .isEqualTo(BigInteger.valueOf(94_300));
    }

    /**
     * Review of #74: the comparative balance sheet reads this year and last year on one snapshot. A
     * journal dated last year, posted between the two reads, is in neither, so last year's figures never
     * show a journal that this year's cumulative balances leave out.
     */
    @Test
    void aJournalPostedBetweenTheTwoYearsOfAComparativeStatementIsInNeither() throws Exception {
        Fixture f = ledger();
        LocalDate from = YEAR;
        LocalDate to = YEAR.plusYears(1).minusDays(1);
        java.util.concurrent.atomic.AtomicBoolean posted = new java.util.concurrent.atomic.AtomicBoolean();
        Mockito.doAnswer(invocation -> {
                    Object activity = invocation.callRealMethod();
                    if (posted.compareAndSet(false, true)) {
                        Thread poster = new Thread(() -> journal(f, EARLIER.plusDays(20), "5000", "1000", 700, "between"));
                        poster.start();
                        poster.join();
                    }
                    return activity;
                })
                .when(statementRepository)
                .findActivityThrough(Mockito.any(), Mockito.any(), Mockito.any());
        com.societix.treasury.internal.FinancialStatementService.Comparative<
                        com.societix.treasury.domain.FinancialStatementCalculator.BalanceSheet> statement;
        try {
            statement = statementService.comparativeBalanceSheet(f.society(), from, to);
        } finally {
            Mockito.reset(statementRepository);
        }
        assertThat(posted).isTrue();
        assertThat(statement.previousYear().totalAssetsMinor())
                .as("last year's figures leave out the journal posted during the read")
                .isEqualTo(statementService.balanceSheet(f.society(), from.minusYears(1), to.minusYears(1))
                        .totalAssetsMinor().add(BigInteger.valueOf(700)));
        assertThat(statement.current().totalAssetsMinor().subtract(statement.previousYear().totalAssetsMinor()))
                .as("this year's balances move from last year's by this year's journals only")
                .isEqualTo(BigInteger.valueOf(-4_000));
    }

    private record Fixture(UUID society, UUID reader, UUID treasurer, UUID checker) {}

    private Fixture fixture() {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                        "Report Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MONTHLY"))
                .getId();
        for (LocalDate year : List.of(YEAR, EARLIER)) {
            inSociety(society, () -> jdbc.update("insert into accounting_period(tenant_id, starts_on, ends_on, origin) "
                    + "select ?, starts_on, ends_on, 'GENERATED' from accounting_period_ranges(?, 'MONTHLY')", society, year));
        }
        return new Fixture(society, member(society), member(society), member(society));
    }

    /**
     * Two years ago: a fund contribution of 100,000 to the bank and a 1,000 expense. Last year:
     * expenses of 1,500 and 1,000 on day 10 and 1,500 on day 40, all paid from the bank.
     */
    private Fixture ledger() {
        Fixture f = fixture();
        journal(f, EARLIER.plusDays(5), "1000", "3000", 100_000, "e1");
        journal(f, EARLIER.plusDays(6), "5000", "1000", 1_000, "e2");
        journal(f, YEAR.plusDays(10), "5000", "1000", 1_500, "y1");
        journal(f, YEAR.plusDays(10), "5000", "1000", 1_000, "y2");
        journal(f, YEAR.plusDays(40), "5000", "1000", 1_500, "y3");
        return f;
    }

    private void journal(Fixture f, LocalDate date, String debit, String credit, long amount, String key) {
        adjustments.post(f.society, f.treasurer, date, "Report test " + key,
                List.of(new JournalLine(debit, amount, 0, null), new JournalLine(credit, 0, amount, null)), key);
    }

    private UUID vendorWithPan(Fixture f) throws Exception {
        String body = """
                {"legalName": "Clean Co LLP", "displayName": "Clean Co", "gstin": "27ABCDE1234F1Z5",
                 "pan": "ABCDE1234F", "tdsSectionDefault": "194c", "category": "housekeeping"}
                """;
        UUID vendor = UUID.fromString(json(mvc.perform(post("/api/v1/vendors")
                                .with(actor(f.society, f.treasurer, "TREASURER"))
                                .header("Idempotency-Key", "vendor-" + f.society)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isCreated()))
                .get("id").asText());
        inSociety(f.society, () -> jdbc.update("""
                INSERT INTO vendor_bank_revision (id, tenant_id, vendor_id, account_last4, account_enc, ifsc,
                    beneficiary_name, status, proposed_by, proposed_at, approved_by, approved_at, valid_during,
                    idempotency_key)
                VALUES (gen_random_uuid(), ?, ?, '1234', ?, 'HDFC0001234', 'Clean Co', 'APPROVED', ?,
                    now() - interval '1 minute', ?, now() - interval '30 seconds',
                    tstzrange(now() - interval '30 seconds', NULL, '[)'), ?)
                """, f.society, vendor, new byte[32], f.treasurer, f.checker, "bank-" + vendor));
        return vendor;
    }

    private void executedPayout(Fixture f, UUID vendor, LocalDate date, String key) {
        var requested = payouts.request(f.society, f.treasurer, vendor, date, 100_000, 18_000, 2_000, key);
        var approved = payouts.approve(f.society, f.checker, requested.id(), requested.version(), key + "-approve");
        var submitted = payouts.submitForExecution(f.society, f.treasurer, approved.id(), approved.version(), key + "-submit");
        payouts.confirmProviderExecution(f.society, new ProviderPayoutConfirmation(
                submitted.id(), "UTR-" + key, "event-" + key, submitted.netAmountMinor()));
    }

    private UUID member(UUID society) {
        UUID user = UUID.randomUUID();
        jdbc.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                user, "report-it-" + user, new byte[] {1});
        inSociety(society, () -> jdbc.update("insert into society_membership (id, tenant_id, identity_id, "
                        + "membership_type, status, authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(), society, user));
        return user;
    }

    private static RequestPostProcessor actor(UUID society, UUID user, String role) {
        return jwt().jwt(token -> token
                        .subject("report-it-" + user)
                        .claim("tenantId", society.toString())
                        .claim("userId", user.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private ResultActions read(Fixture f, String path) throws Exception {
        return mvc.perform(get(path).with(actor(f.society, f.reader, "AUDITOR")));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static String label(LocalDate start) {
        return start.getYear() + "-" + "%02d".formatted((start.getYear() + 1) % 100);
    }

    private <T> T inSociety(UUID society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
