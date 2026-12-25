package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.JournalLine;
import com.societix.treasury.domain.PostingSource;
import com.societix.treasury.internal.AccountingPeriodCloseService;
import com.societix.treasury.internal.AccountingPeriodRequestService;
import com.societix.treasury.internal.AccountingPeriodService;
import com.societix.treasury.internal.LedgerAdjustmentService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-100 part 2B acceptance tests. The numbers are the plan's test numbers
 * ({@code docs/delivery/tasks/SOC-100-accounting-periods.md}).
 *
 * <p>A period can close only after it has ended, so every society here also has last financial year's
 * periods, added in SQL the way SOC-200's import will. The tests then work on any date. Statements run as
 * the application's runtime role, except where a helper says it uses the owner.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AccountingPeriodCloseIT {

    private static final String PERIODS = "/api/v1/accounting-periods/";
    private static final String REQUESTS = "/api/v1/accounting-period-requests";
    private static final String ADJUSTMENTS = "/api/v1/ledger/adjustments";
    private static final LocalDate THIS_YEAR =
            AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC()));
    /** 1 April of last financial year, whose periods have all ended. */
    private static final LocalDate YEAR = THIS_YEAR.minusYears(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper jsonMapper;
    @Autowired PostgreSQLContainer postgres;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SocietyOnboardingService onboarding;
    @Autowired AccountingPeriodService periodService;
    @Autowired AccountingPeriodCloseService closes;
    @Autowired AccountingPeriodRequestService requests;
    @Autowired LedgerAdjustmentService adjustments;

    // ---- 9: adjustments ------------------------------------------------------------------------

    @Test
    void closingPeriodAcceptsOnlyAdjustments() throws Exception {
        Fixture f = fixture("MONTHLY");
        long april = period(f, 0);
        UUID payout = approvedPayout(f, YEAR);
        step(f, april, "start-close", f.treasurer, "TREASURER").andExpect(status().isOk());

        mvc.perform(post("/api/v1/payouts/" + payout + "/execute").with(actor(f.society, f.treasurer, "TREASURER"))
                        .header("Idempotency-Key", "execute").header("If-Match", "\"1\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.not("SOC-409-STALE-VERSION")));
        assertThatThrownBy(() -> inSociety(f.society, () -> periodService.resolveForPosting(
                        f.society, YEAR, EntryKind.ORDINARY, PostingSource.USER)))
                .isInstanceOf(AccountingPeriodConflictException.class);
        sqlFails(f.society, "23514", ordinaryJournal(f.society, april, YEAR, "ordinary"));

        adjust(f, adjustment(YEAR, " ", 500), "no-reason")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        adjust(f, adjustment(YEAR, "Accrue April water bill", 500), "accrual")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.periodId").value(april))
                .andExpect(jsonPath("$.date").value(YEAR.toString()))
                .andExpect(jsonPath("$.reason").value("Accrue April water bill"))
                .andExpect(jsonPath("$.postedBy").value(f.treasurer.toString()))
                .andExpect(jsonPath("$.lines[0].accountCode").value("5000"))
                .andExpect(jsonPath("$.lines[0].debitMinor").value(500))
                .andExpect(jsonPath("$.lines[1].creditMinor").value(500));
        assertThat(count(f.society, "ledger_transaction", "entry_kind = 'ADJUSTMENT' "
                        + "and adjustment_reason = 'Accrue April water bill' and period_id = " + april))
                .isEqualTo(1);

        step(f, april, "confirm-close", f.secretary, "SECRETARY").andExpect(status().isOk());
        adjust(f, adjustment(YEAR, "Too late", 100), "too-late")
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-ACCOUNTING-PERIOD"));
        adjust(f, adjustment(YEAR.minusDays(1), "No period", 100), "uncovered").andExpect(status().isConflict());
        assertThat(count(f.society, "ledger_transaction", "true")).isEqualTo(1);
    }

    @Test
    void adjustmentsAreBalancedIdempotentAndForTreasurersOnly() throws Exception {
        Fixture f = fixture("ANNUAL");
        String body = adjustment(YEAR, "Reclassify repair cost", 700);

        for (String role : List.of("SECRETARY", "AUDITOR", "OWNER")) {
            send(ADJUSTMENTS, f.society, f.secretary, role, "role", body).andExpect(status().isForbidden());
        }
        for (String lines : List.of(
                line("5000", 700, 0) + "," + line("1000", 0, 699),
                line("5000", 700, 700) + "," + line("1000", 700, 700),
                line("5000", -700, 0) + "," + line("1000", 0, -700),
                line("5000", 700, 0) + "," + line("9999", 0, 700))) {
            adjust(f, journal(YEAR, "Invalid", lines), "invalid")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-ACCOUNTING-PERIOD"));
        }
        adjust(f, journal(YEAR, "One line", line("5000", 700, 0)), "one-line").andExpect(status().isBadRequest());
        // Fractional paise are refused at deserialization, not truncated into a balanced 10-paise entry.
        for (String lines : List.of(
                "{\"accountCode\":\"5000\",\"debitMinor\":10.9,\"creditMinor\":0},"
                        + "{\"accountCode\":\"1000\",\"debitMinor\":0,\"creditMinor\":10.9}",
                "{\"accountCode\":\"5000\",\"debitMinor\":100.9,\"creditMinor\":0}," + line("1000", 0, 100),
                line("5000", 100, 0) + ",{\"accountCode\":\"1000\",\"debitMinor\":0,\"creditMinor\":100.9}")) {
            adjust(f, journal(YEAR, "Fractional", lines), "fractional-" + lines.hashCode())
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-ACCOUNTING-PERIOD"));
        }
        assertThat(count(f.society, "ledger_transaction", "true")).isZero();
        mvc.perform(post(ADJUSTMENTS).with(actor(f.society, f.treasurer, "TREASURER"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("Idempotency-Key")));
        assertThat(count(f.society, "ledger_transaction", "true")).isZero();

        // The caller's key cannot collide with the key another posting path derives, such as a payout's.
        MvcResult created = adjust(f, body, "vendor-payout:1").andExpect(status().isCreated()).andReturn();
        JsonNode posted = jsonMapper.readTree(created.getResponse().getContentAsString());
        // The Location is a readable adjustment of this society only.
        String location = created.getResponse().getHeader("Location");
        assertThat(location).isEqualTo(ADJUSTMENTS + "/" + posted.get("id").asText());
        assertThat(read(mvc.perform(get(location).with(actor(f.society, f.auditor, "AUDITOR")))
                        .andExpect(status().isOk())))
                .isEqualTo(posted);
        mvc.perform(get(location).with(actor(f.society, f.secretary, "OWNER"))).andExpect(status().isForbidden());
        Fixture other = fixture("ANNUAL");
        mvc.perform(get(location).with(actor(other.society, other.treasurer, "TREASURER")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-ACCOUNTING-PERIOD"));
        assertThat(text(f.society, "select idempotency_key from ledger_transaction"))
                .isEqualTo("adjustment:vendor-payout:1");

        close(f, period(f, 0));
        assertThat(read(adjust(f, body, "vendor-payout:1").andExpect(status().isCreated()))).isEqualTo(posted);
        for (String different : List.of(
                adjustment(YEAR.plusDays(1), "Reclassify repair cost", 700),
                adjustment(YEAR, "Another reason", 700),
                adjustment(YEAR, "Reclassify repair cost", 701))) {
            adjust(f, different, "vendor-payout:1")
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.detail").value(containsString("another adjustment")));
        }
        send(ADJUSTMENTS, f.society, member(f.society), "TREASURER", "vendor-payout:1", body)
                .andExpect(status().isConflict());
        assertThat(count(f.society, "ledger_transaction", "true")).isEqualTo(1);
    }

    @Test
    void simultaneousAdjustmentsWithOneKeyPostOnce() throws Exception {
        Fixture f = fixture("ANNUAL");

        assertThat(whileUncommitted(() -> postAdjustment(f, "same"), () -> postAdjustment(f, "same"))).isNull();
        assertThat(count(f.society, "ledger_transaction", "true")).isEqualTo(1);
        assertThat(count(f.society, "ledger_entry", "true")).isEqualTo(2);
    }

    // ---- 11: start, confirm and reject -----------------------------------------------------------

    @Test
    void closeRequiresTreasurerStartAndDifferentSecretaryOrAuditorConfirm() throws Exception {
        Fixture f = fixture("MONTHLY");
        long april = period(f, 0);
        long may = period(f, 1);
        long current = inSociety(f.society, () -> jdbc.queryForObject(
                "select id from accounting_period where ? between starts_on and ends_on", Long.class,
                AccountingCalendar.today(Clock.systemUTC())));

        for (String role : List.of("SECRETARY", "AUDITOR", "OWNER")) {
            step(f, april, "start-close", f.secretary, role).andExpect(status().isForbidden());
        }
        refused(step(f, current, "start-close", f.treasurer, "TREASURER"), "not ended");
        refused(step(f, may, "start-close", f.treasurer, "TREASURER"), "date order");
        refused(step(f, april, "confirm-close", f.secretary, "SECRETARY"), "not closing");

        step(f, april, "start-close", f.treasurer, "TREASURER")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSING"))
                .andExpect(jsonPath("$.closingStartedBy").value(f.treasurer.toString()))
                .andExpect(jsonPath("$.closedBy").isEmpty());
        refused(step(f, april, "start-close", f.treasurer, "TREASURER"), "Only an open");
        refused(step(f, may, "start-close", f.treasurer, "TREASURER"), "date order");

        step(f, april, "confirm-close", f.secretary, "TREASURER").andExpect(status().isForbidden());
        // The starter is compared by user id, so holding a confirming role as well does not help.
        for (String role : List.of("SECRETARY", "AUDITOR")) {
            refused(step(f, april, "confirm-close", f.treasurer, role), "cannot confirm");
        }

        // The database never lets an unbalanced journal commit, so the owner plants one past the triggers.
        UUID corrupt = UUID.randomUUID();
        asOwnerWithoutTriggers(
                "insert into ledger_transaction(id, tenant_id, txn_date, description, source_type, source_ref, "
                        + "idempotency_key, period_id, posted_by) values ('" + corrupt + "', '" + f.society + "', '"
                        + YEAR + "', 'Corrupt', 'TEST', 'test', 'corrupt', " + april + ", 'test')",
                "insert into ledger_entry(tenant_id, txn_id, account_id, debit_minor) select tenant_id, '" + corrupt
                        + "', id, 1 from ledger_account where tenant_id = '" + f.society + "' and code = '5000'");
        refused(step(f, april, "confirm-close", f.secretary, "SECRETARY"), "debits and credits differ");
        guardRefuses(f, "debits and credits", closeSql(april, f.secretary));
        asOwnerWithoutTriggers("delete from ledger_entry where txn_id = '" + corrupt + "'",
                "delete from ledger_transaction where id = '" + corrupt + "'");

        step(f, april, "confirm-close", f.secretary, "SECRETARY")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.closingStartedBy").value(f.treasurer.toString()))
                .andExpect(jsonPath("$.closedBy").value(f.secretary.toString()));
        step(f, may, "start-close", f.treasurer, "TREASURER").andExpect(status().isOk());
        step(f, may, "confirm-close", f.auditor, "AUDITOR")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.closedBy").value(f.auditor.toString()));
    }

    @Test
    void starterOrConfirmerCanRejectACloseWithAReason() throws Exception {
        Fixture f = fixture("MONTHLY");
        long april = period(f, 0);
        String reject = PERIODS + april + "/reject-close";
        String reason = "{\"reason\":\"Water bill is missing\"}";

        refused(send(reject, f.society, f.secretary, "SECRETARY", "too-early", reason), "not closing");
        step(f, april, "start-close", f.treasurer, "TREASURER").andExpect(status().isOk());
        // Malformed requests follow the shared validation contract.
        send(reject, f.society, f.secretary, "SECRETARY", "malformed", "{")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-ACCOUNTING-PERIOD"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
        send(reject, f.society, f.secretary, "SECRETARY", "blank", "{\"reason\":\" \"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        send(reject, f.society, f.secretary, "OWNER", "owner", reason).andExpect(status().isForbidden());
        // A treasurer who did not start this close is neither the starter nor a confirmer.
        send(reject, f.society, member(f.society), "TREASURER", "other", reason).andExpect(status().isForbidden());

        send(reject, f.society, f.treasurer, "TREASURER", "by-starter", reason)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.closingStartedBy").isEmpty())
                .andExpect(jsonPath("$.closingStartedAt").isEmpty());
        assertThat(text(f.society, "select from_status || ' ' || to_status || ' ' || reason "
                        + "from accounting_period_event where action = 'CLOSE_REJECTED'"))
                .isEqualTo("CLOSING OPEN Water bill is missing");
        inSociety(f.society, () -> jdbc.update(ordinaryJournal(f.society, april, YEAR, "open-again"))
                + jdbc.update(lines(f.society, "open-again")));

        for (String role : List.of("SECRETARY", "AUDITOR")) {
            step(f, april, "start-close", f.treasurer, "TREASURER").andExpect(status().isOk());
            send(reject, f.society, f.auditor, role, "by-" + role, reason)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("OPEN"));
        }
    }

    @Test
    void closeStepsAreIdempotent() throws Exception {
        Fixture f = fixture("MONTHLY");
        long april = period(f, 0);
        String start = PERIODS + april + "/start-close";
        String confirm = PERIODS + april + "/confirm-close";
        String reject = PERIODS + april + "/reject-close";

        JsonNode started = read(send(start, f.society, f.treasurer, "TREASURER", "k1", null).andExpect(status().isOk()));
        assertThat(read(send(start, f.society, f.treasurer, "TREASURER", "k1", null).andExpect(status().isOk())))
                .isEqualTo(started);
        // The same key for another person, period, action or reason is a conflict.
        refused(send(start, f.society, member(f.society), "TREASURER", "k1", null), "already used");
        refused(send(PERIODS + period(f, 1) + "/start-close", f.society, f.treasurer, "TREASURER", "k1", null),
                "already used");
        refused(send(reject, f.society, f.treasurer, "TREASURER", "k1", "{\"reason\":\"x\"}"), "already used");

        send(reject, f.society, f.auditor, "AUDITOR", "k2", "{\"reason\":\"First\"}").andExpect(status().isOk());
        send(reject, f.society, f.auditor, "AUDITOR", "k2", "{\"reason\":\"First\"}").andExpect(status().isOk());
        refused(send(reject, f.society, f.auditor, "AUDITOR", "k2", "{\"reason\":\"Second\"}"), "already used");

        // A late repeat of the first start reports the period as it is now and does not start it again.
        send(start, f.society, f.treasurer, "TREASURER", "k1", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"));

        send(start, f.society, f.treasurer, "TREASURER", "k3", null).andExpect(status().isOk());
        JsonNode closed = read(send(confirm, f.society, f.secretary, "SECRETARY", "k4", null).andExpect(status().isOk()));
        assertThat(read(send(confirm, f.society, f.secretary, "SECRETARY", "k4", null).andExpect(status().isOk())))
                .isEqualTo(closed);
        assertThat(actions(f)).isEqualTo("CLOSING_STARTED,CLOSE_REJECTED,CLOSING_STARTED,PERIOD_CLOSED");

        for (String path : List.of(start, confirm)) {
            mvc.perform(post(path).with(actor(f.society, f.treasurer, path.equals(start) ? "TREASURER" : "AUDITOR")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value(containsString("Idempotency-Key")));
            send(path, f.society, f.treasurer, path.equals(start) ? "TREASURER" : "AUDITOR", " ", null)
                    .andExpect(status().isBadRequest());
        }
    }

    // ---- 12: concurrency ---------------------------------------------------------------------------

    @Test
    void concurrentPostingCannotSlipIntoPeriodBeingClosed() throws Exception {
        Fixture f = fixture("MONTHLY");
        long april = period(f, 0);
        Runnable ordinary = () -> inSociety(f.society, () -> {
            jdbc.update(ordinaryJournal(f.society, april, YEAR, "racing"));
            return jdbc.update(lines(f.society, "racing"));
        });

        // A posting already in progress: the close waits for it, then starts.
        assertThat(whileUncommitted(ordinary, () -> closes.startClose(f.society, f.treasurer, april, "start"))).isNull();
        assertThat(count(f.society, "ledger_transaction", "idempotency_key = 'racing'")).isEqualTo(1);
        closes.rejectClose(f.society, f.treasurer, false, april, "Try the other order", "reject");

        // A close already in progress: the posting waits, then sees CLOSING, in the service and in the trigger.
        Throwable refused = whileUncommitted(
                () -> closes.startClose(f.society, f.treasurer, april, "start-2"),
                () -> inSociety(f.society, () -> periodService.resolveForPosting(
                        f.society, YEAR, EntryKind.ORDINARY, PostingSource.USER)));
        assertThat(refused).isInstanceOf(AccountingPeriodConflictException.class);
        closes.rejectClose(f.society, f.treasurer, false, april, "And the trigger", "reject-2");
        refused = whileUncommitted(
                () -> closes.startClose(f.society, f.treasurer, april, "start-3"),
                () -> inSociety(f.society, () -> jdbc.update(ordinaryJournal(f.society, april, YEAR, "late"))));
        assertThat(refused).rootCause().hasMessageContaining("CLOSING and does not accept this posting");

        // The same for an adjustment and the confirmation, which takes the trial balance.
        assertThat(whileUncommitted(
                        () -> postAdjustment(f, "before"),
                        () -> closes.confirmClose(f.society, f.secretary, april, "confirm")))
                .isNull();
        assertThat(count(f.society, "accounting_period", "status = 'CLOSED'")).isEqualTo(1);

        Fixture g = fixture("ANNUAL");
        long year = period(g, 0);
        closes.startClose(g.society, g.treasurer, year, "start");
        refused = whileUncommitted(
                () -> closes.confirmClose(g.society, g.secretary, year, "confirm"), () -> postAdjustment(g, "after"));
        assertThat(refused).isInstanceOf(AccountingPeriodConflictException.class);
        assertThat(count(g.society, "ledger_transaction", "true")).isZero();
    }

    @Test
    void racingPeriodChangesRunOneAtATimeAndTheSecondIsCheckedAgain() throws Exception {
        Fixture f = fixture("MONTHLY");
        long april = period(f, 0);
        long may = period(f, 1);

        assertThat(whileUncommitted(
                        () -> closes.startClose(f.society, f.treasurer, april, "a"),
                        () -> closes.startClose(f.society, UUID.randomUUID(), april, "b")))
                .isInstanceOf(AccountingPeriodConflictException.class);
        assertThat(whileUncommitted(
                        () -> closes.confirmClose(f.society, f.secretary, april, "c"),
                        () -> closes.rejectClose(f.society, f.auditor, true, april, "No", "d")))
                .isInstanceOf(AccountingPeriodConflictException.class);

        // A reopen against the close of the next period, in both orders.
        UUID first = raiseReopen(f, april, "reopen-1");
        assertThat(whileUncommitted(
                        () -> closes.startClose(f.society, f.treasurer, may, "e"),
                        () -> requests.approve(f.society, f.secretary, true, first, "f")))
                .isInstanceOf(AccountingPeriodConflictException.class)
                .hasMessageContaining("is closing");
        closes.rejectClose(f.society, f.treasurer, false, may, "Reopen April first", "g");
        assertThat(whileUncommitted(
                        () -> requests.approve(f.society, f.secretary, true, first, "h"),
                        () -> closes.startClose(f.society, f.treasurer, may, "i")))
                .isInstanceOf(AccountingPeriodConflictException.class)
                .hasMessageContaining("date order");
        assertThat(statuses(f)).startsWith("CLOSING,OPEN,OPEN");

        // A manual edit against a close, in both orders.
        Fixture m = fixture("MANUAL");
        long manual = period(m, 0);
        String edit = "{\"kind\":\"MANUAL_EDIT\",\"periodId\":" + manual + ",\"endsOn\":\"" + YEAR.plusDays(99) + "\"}";
        UUID stale = raise(m, edit, "edit-1");
        assertThat(whileUncommitted(
                        () -> closes.startClose(m.society, m.treasurer, manual, "a"),
                        () -> requests.approve(m.society, m.secretary, true, stale, "b")))
                .isInstanceOf(AccountingPeriodConflictException.class);
        closes.rejectClose(m.society, m.treasurer, false, manual, "Fix the dates first", "c");
        assertThat(whileUncommitted(
                        () -> requests.approve(m.society, m.secretary, true, stale, "d"),
                        () -> closes.startClose(m.society, m.treasurer, manual, "e")))
                .isNull();
        assertThat(text(m.society, "select status || ' ' || ends_on from accounting_period where id = " + manual))
                .isEqualTo("CLOSING " + YEAR.plusDays(99));
    }

    // ---- 13: reopen ----------------------------------------------------------------------------------

    @Test
    void reopenOnlyMostRecentClosedPeriodBeforeFinancialYearClose() throws Exception {
        Fixture f = fixture("MONTHLY");
        long april = period(f, 0);
        long may = period(f, 1);
        long june = period(f, 2);
        close(f, april);
        close(f, may);

        raiseRefused(f, reopen(april, "Wrong month"), 409, "most recent closed");
        raiseRefused(f, reopen(june, "Not closed"), 409, "Only a closed");
        raiseRefused(f, "{\"kind\":\"REOPEN\",\"periodId\":" + may + "}", 400, "needs a reason");
        raiseRefused(f, "{\"kind\":\"REOPEN\",\"reason\":\"No period\"}", 400, "needs periodId");
        raiseRefused(f, reopen(Long.MAX_VALUE, "Unknown"), 404, "not found");
        step(f, june, "start-close", f.treasurer, "TREASURER").andExpect(status().isOk());
        raiseRefused(f, reopen(may, "June is closing"), 409, "is closing");
        send(PERIODS + june + "/reject-close", f.society, f.treasurer, "TREASURER", "free", "{\"reason\":\"Later\"}")
                .andExpect(status().isOk());
        send(REQUESTS, f.society, f.secretary, "SECRETARY", "role", reopen(may, "Role")).andExpect(status().isForbidden());

        UUID request = raise(f, reopen(may, "Missed electricity bill"), "reopen");
        String approve = REQUESTS + "/" + request + "/approve";
        assertThat(statuses(f)).startsWith("CLOSED,CLOSED,OPEN");
        send(approve, f.society, f.treasurer, "TREASURER", "treasurer", null).andExpect(status().isForbidden());
        refused(send(approve, f.society, f.treasurer, "SECRETARY", "self", null), "maker cannot decide");
        send(approve, f.society, f.auditor, "AUDITOR", "approve", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("REOPEN"))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.periodId").value(may));

        // CLOSING, not OPEN: adjustments only, and nobody can turn it into OPEN with a rejection.
        mvc.perform(get(PERIODS + may).with(actor(f.society, f.auditor, "AUDITOR")))
                .andExpect(jsonPath("$.status").value("CLOSING"))
                .andExpect(jsonPath("$.closingStartedBy").value(f.treasurer.toString()))
                .andExpect(jsonPath("$.closedBy").isEmpty())
                .andExpect(jsonPath("$.closedAt").isEmpty());
        LocalDate inMay = YEAR.plusMonths(1);
        sqlFails(f.society, "23514", ordinaryJournal(f.society, may, inMay, "ordinary"));
        adjust(f, adjustment(inMay, "Electricity bill", 900), "bill").andExpect(status().isCreated());
        for (UUID user : List.of(f.treasurer, f.secretary)) {
            refused(send(PERIODS + may + "/reject-close", f.society, user, "SECRETARY", "to-open-" + user,
                    "{\"reason\":\"Open it\"}"), "must be closed again");
        }
        guardRefuses(f, "can only be closed again", "update accounting_period set status = 'OPEN', closing_started_by = null, "
                + "closing_started_at = null where id = " + may);

        // It closes again through the normal confirm step, by somebody other than the reopen's maker.
        refused(step(f, may, "confirm-close", f.treasurer, "SECRETARY"), "cannot confirm");
        step(f, may, "confirm-close", f.auditor, "AUDITOR").andExpect(status().isOk());

        // The used approval does not reopen it a second time, not even in SQL.
        refused(send(approve, f.society, f.secretary, "SECRETARY", "again", null), "already decided");
        guardRefuses(f, "needs an approved request", reopenSql(may, f.treasurer));
        guardRefuses(f, "only the most recent CLOSED", reopenSql(april, f.treasurer));

        UUID rejected = raise(f, reopen(may, "Another bill"), "reopen-2");
        send(REQUESTS + "/" + rejected + "/reject", f.society, f.auditor, "AUDITOR", "no", "{\"reason\":\"Post it in June\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        assertThat(statuses(f)).startsWith("CLOSED,CLOSED,OPEN");
    }

    @Test
    void auditorsDecideOnlyReopenAndFinancialYearCloseRequests() throws Exception {
        Fixture f = fixture("MONTHLY");
        UUID modeChange = raise(f, "{\"kind\":\"MODE_CHANGE\",\"mode\":\"ANNUAL\"}", "mode");

        for (String decision : List.of("approve", "reject")) {
            send(REQUESTS + "/" + modeChange + "/" + decision, f.society, f.auditor, "AUDITOR", decision,
                            "{\"reason\":\"No\"}")
                    .andExpect(status().isForbidden());
        }
        assertThat(count(f.society, "accounting_period_request", "status = 'PENDING'")).isEqualTo(1);
    }

    // ---- 14: financial-year close ----------------------------------------------------------------------

    @Test
    void financialYearCloseLocksAllMonthsPermanently() throws Exception {
        Fixture f = fixture("MONTHLY");
        String closeYear = yearClose(YEAR);
        for (int month = 0; month < 11; month++) {
            close(f, period(f, month));
        }
        long march = period(f, 11);
        step(f, march, "start-close", f.treasurer, "TREASURER").andExpect(status().isOk());
        raiseRefused(f, closeYear, 409, "must be closed first");
        step(f, march, "confirm-close", f.secretary, "SECRETARY").andExpect(status().isOk());

        raiseRefused(f, "{\"kind\":\"FINANCIAL_YEAR_CLOSE\"}", 400, "needs financialYear");
        raiseRefused(f, yearClose(YEAR.minusYears(5)), 404, "Financial year was not found");
        raiseRefused(f, yearClose(THIS_YEAR), 409, "must be closed first");
        send(REQUESTS, f.society, f.secretary, "SECRETARY", "role", closeYear).andExpect(status().isForbidden());

        // Any other pending request blocks the close, both when it is requested and when it is approved.
        UUID pendingReopen = raise(f, reopen(march, "Maybe"), "reopen");
        raiseRefused(f, closeYear, 409, "pending");
        send(REQUESTS + "/" + pendingReopen + "/reject", f.society, f.secretary, "SECRETARY", "no", "{\"reason\":\"No\"}")
                .andExpect(status().isOk());
        JsonNode request = read(send(REQUESTS, f.society, f.treasurer, "TREASURER", "year", closeYear)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.financialYearStart").value(YEAR.toString()))
                .andExpect(jsonPath("$.effectiveFrom").isEmpty()));
        assertThat(read(send(REQUESTS, f.society, f.treasurer, "TREASURER", "year", closeYear))).isEqualTo(request);
        refused(send(REQUESTS, f.society, f.treasurer, "TREASURER", "year", yearClose(THIS_YEAR)), "already used");
        String approve = REQUESTS + "/" + request.get("id").asText() + "/approve";
        UUID later = raise(f, "{\"kind\":\"MODE_CHANGE\",\"mode\":\"ANNUAL\"}", "mode");
        refused(send(approve, f.society, f.auditor, "AUDITOR", "early", null), "pending");
        guardRefuses(f, "still pending", "update accounting_financial_year set status = 'CLOSED', closed_by = '"
                + f.auditor + "', closed_at = now() where starts_on = '" + YEAR + "'");
        send(REQUESTS + "/" + later + "/reject", f.society, f.secretary, "SECRETARY", "later", "{\"reason\":\"Later\"}")
                .andExpect(status().isOk());

        refused(send(approve, f.society, f.treasurer, "AUDITOR", "self", null), "maker cannot decide");
        assertThat(yearStatus(f, YEAR)).isEqualTo("OPEN");
        send(approve, f.society, f.auditor, "AUDITOR", "approve", null).andExpect(status().isOk());
        assertThat(yearStatus(f, YEAR)).isEqualTo("CLOSED");
        assertThat(yearStatus(f, THIS_YEAR)).isEqualTo("OPEN");

        // Permanent: no reopen through the API, and no transition, posting or year reopening in SQL.
        raiseRefused(f, reopen(march, "Too late"), 409, "permanently closed");
        raiseRefused(f, closeYear, 409, "permanently closed");
        adjust(f, adjustment(YEAR, "Too late", 100), "too-late").andExpect(status().isConflict());
        for (int month = 0; month < 12; month++) {
            guardRefuses(f, "financial year of this accounting period is closed", reopenSql(period(f, month), f.treasurer));
        }
        sqlFails(f.society, "23514", "update accounting_financial_year set status = 'OPEN', closed_by = null, "
                + "closed_at = null where starts_on = '" + YEAR + "'");
        assertThat(count(f.society, "accounting_period", "status = 'CLOSED'")).isEqualTo(12);
        // Corrections go into the current year instead (R6.5).
        adjust(f, adjustment(THIS_YEAR, "Prior-year correction", 100), "current").andExpect(status().isCreated());
    }

    @Test
    void financialYearCloseNeedsTheWholeYearCovered() throws Exception {
        Fixture f = fixture("MANUAL");
        long partial = period(f, 0);
        close(f, partial);
        raiseRefused(f, yearClose(YEAR), 409, "must cover every day from " + YEAR + " to " + THIS_YEAR.minusDays(1));
        guardRefuses(f, "must cover 1 April to 31 March", "update accounting_financial_year set status = 'CLOSED', "
                + "closed_by = '" + f.auditor + "', closed_at = now() where starts_on = '" + YEAR + "'");

        inSociety(f.society, () -> jdbc.update(insertPeriod(f.society, YEAR.plusDays(30), THIS_YEAR.minusDays(1))));
        raiseRefused(f, yearClose(YEAR), 409, "must be closed first");
        close(f, period(f, 1));
        UUID request = raise(f, yearClose(YEAR), "year");
        send(REQUESTS + "/" + request + "/approve", f.society, f.secretary, "SECRETARY", "approve", null)
                .andExpect(status().isOk());
        assertThat(yearStatus(f, YEAR)).isEqualTo("CLOSED");
        // The next year carries on normally.
        raise(f, "{\"kind\":\"MANUAL_CREATE\",\"startsOn\":\"" + THIS_YEAR + "\",\"endsOn\":\""
                + THIS_YEAR.plusDays(29) + "\"}", "next-year");
    }

    @Test
    void financialYearCloseNeedsCoverFromFirstApril() throws Exception {
        // Reaching 31 March is not enough: periods that start after 1 April leave days that no period covers.
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                        "Close Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MANUAL"))
                .getId();
        inSociety(society, () -> jdbc.update(insertPeriod(society, YEAR.plusDays(30), THIS_YEAR.minusDays(1))));
        Fixture f = new Fixture(society, member(society), member(society), member(society));
        close(f, period(f, 0));

        raiseRefused(f, yearClose(YEAR), 409, "must cover every day from " + YEAR + " to " + THIS_YEAR.minusDays(1));
        guardRefuses(f, "must cover 1 April to 31 March", "update accounting_financial_year set status = 'CLOSED', "
                + "closed_by = '" + f.auditor + "', closed_at = now() where starts_on = '" + YEAR + "'");
        assertThat(yearStatus(f, YEAR)).isEqualTo("OPEN");
    }

    // ---- 15: history and events ------------------------------------------------------------------------

    @Test
    void everyTransitionWritesAuditRowAndOutboxEventAtomically() throws Exception {
        Fixture f = fixture("ANNUAL");
        long year = period(f, 0);
        step(f, year, "start-close", f.treasurer, "TREASURER").andExpect(status().isOk());
        send(PERIODS + year + "/reject-close", f.society, f.secretary, "SECRETARY", "reject", "{\"reason\":\"Private note\"}")
                .andExpect(status().isOk());
        close(f, year);
        UUID reopen = raise(f, reopen(year, "Audit finding"), "reopen");
        send(REQUESTS + "/" + reopen + "/approve", f.society, f.auditor, "AUDITOR", "approve", null)
                .andExpect(status().isOk());
        step(f, year, "confirm-close", f.secretary, "SECRETARY").andExpect(status().isOk());
        UUID yearClose = raise(f, yearClose(YEAR), "year");
        send(REQUESTS + "/" + yearClose + "/approve", f.society, f.auditor, "AUDITOR", "approve-year", null)
                .andExpect(status().isOk());

        assertThat(actions(f)).isEqualTo("CLOSING_STARTED,CLOSE_REJECTED,CLOSING_STARTED,PERIOD_CLOSED,"
                + "REQUEST_RAISED,REQUEST_APPROVED,PERIOD_REOPENED,PERIOD_CLOSED,"
                + "REQUEST_RAISED,REQUEST_APPROVED,FINANCIAL_YEAR_CLOSED");
        assertThat(inSociety(f.society, () -> jdbc.queryForList(
                        "select event_type from outbox where event_type <> 'treasury.period.created' "
                                + "order by created_at", String.class)))
                .containsExactlyInAnyOrder(
                        "treasury.period.closing-started", "treasury.period.close-rejected",
                        "treasury.period.closing-started", "treasury.period.closed",
                        "treasury.period.request-raised", "treasury.period.request-decided", "treasury.period.reopened",
                        "treasury.period.closed",
                        "treasury.period.request-raised", "treasury.period.request-decided",
                        "treasury.financial-year.closed");
        assertThat(text(f.society, "select actor_id || ' ' || request_id || ' ' || from_status || ' ' || to_status "
                        + "|| ' ' || reason from accounting_period_event where action = 'PERIOD_REOPENED'"))
                .isEqualTo(f.auditor + " " + reopen + " CLOSED CLOSING Audit finding");
        assertThat(text(f.society, "select concat_ws(' ', payload ->> 'periodId', payload ->> 'fromStatus', "
                        + "payload ->> 'toStatus', payload ->> 'actorId', payload ->> 'requestId') from outbox "
                        + "where event_type = 'treasury.period.reopened'"))
                .isEqualTo(year + " CLOSED CLOSING " + f.auditor + " " + reopen);
        assertThat(text(f.society, "select concat_ws(' ', payload ->> 'financialYearStart', payload ->> 'actorId', "
                        + "payload ->> 'requestId') from outbox where event_type = 'treasury.financial-year.closed'"))
                .isEqualTo(YEAR + " " + f.auditor + " " + yearClose);
        // Reasons stay in the database.
        assertThat(count(f.society, "outbox", "payload::text like '%Private note%' or payload::text like '%Audit%'"))
                .isZero();
    }

    @Test
    void aTransitionIsRolledBackWhenItsHistoryOrEventCannotBeWritten() throws Exception {
        for (String table : List.of("outbox", "accounting_period_event")) {
            Fixture f = fixture("ANNUAL");
            long year = period(f, 0);
            asOwner("create function refuse_for_test() returns trigger language plpgsql as "
                            + "$$ begin raise exception 'refused for test'; end $$",
                    "create trigger refuse_for_test before insert on " + table + " for each row when (new.tenant_id = '"
                            + f.society + "') execute function refuse_for_test()");
            try {
                assertThatThrownBy(() -> closes.startClose(f.society, f.treasurer, year, "start"))
                        .rootCause()
                        .hasMessageContaining("refused for test");
            } finally {
                asOwner("drop trigger refuse_for_test on " + table, "drop function refuse_for_test()");
            }
            assertThat(statuses(f)).startsWith("OPEN");
            assertThat(count(f.society, "accounting_period_event", "action = 'CLOSING_STARTED'")).isZero();
            assertThat(count(f.society, "outbox", "event_type = 'treasury.period.closing-started'")).isZero();
        }
    }

    @Test
    void periodEventsAreAppendOnly() {
        Fixture f = fixture("ANNUAL");
        closes.startClose(f.society, f.treasurer, period(f, 0), "start");

        sqlFails(f.society, "42501", "update accounting_period_event set reason = 'changed'");
        sqlFails(f.society, "42501", "delete from accounting_period_event");
        // The trigger refuses the owner too, who does hold the privileges.
        for (String sql : List.of("update accounting_period_event set reason = 'changed'",
                "delete from accounting_period_event", "truncate accounting_period_event")) {
            assertThatThrownBy(() -> asOwner(sql)).hasMessageContaining("append-only");
        }
    }

    // ---- The database refuses what the service refuses ---------------------------------------------------

    @Test
    void databaseRefusesInvalidTransitionsWithoutTheService() throws Exception {
        Fixture f = fixture("MONTHLY");
        long april = period(f, 0);
        long may = period(f, 1);
        long notEnded = inSociety(f.society, () -> jdbc.queryForObject(
                "select max(id) from accounting_period where ends_on >= ?", Long.class,
                AccountingCalendar.today(Clock.systemUTC())));

        guardRefuses(f, "before it has ended", startSql(notEnded, f.treasurer));
        guardRefuses(f, "every earlier accounting period", startSql(may, f.treasurer));
        inSociety(f.society, () -> jdbc.update(startSql(april, f.treasurer)));
        // Swapping the starter would let the original starter confirm their own close.
        guardRefuses(f, "change only with its status", startSql(april, f.secretary));
        guardRefuses(f, "needs a second person", closeSql(april, f.treasurer));
        inSociety(f.society, () -> jdbc.update(closeSql(april, f.secretary)));

        // A reopen needs an approved request by the person recorded as the new starter.
        guardRefuses(f, "needs an approved request", reopenSql(april, f.treasurer));
        UUID pending = raise(f, reopen(april, "Pending only"), "pending");
        guardRefuses(f, "needs an approved request", reopenSql(april, f.treasurer));
        send(REQUESTS + "/" + pending + "/reject", f.society, f.secretary, "SECRETARY", "no", "{\"reason\":\"No\"}")
                .andExpect(status().isOk());
        guardRefuses(f, "needs an approved request", reopenSql(april, f.treasurer));

        // A financial year is created OPEN, and closes only with an approved request.
        guardRefuses(f, "must be created OPEN", "insert into accounting_financial_year(tenant_id, starts_on, status, closed_by, "
                + "closed_at) values ('" + f.society + "', '" + THIS_YEAR.plusYears(5) + "', 'CLOSED', '"
                + f.secretary + "', now())");
        Fixture annual = fixture("ANNUAL");
        close(annual, period(annual, 0));
        guardRefuses(annual, "needs an approved request", "update accounting_financial_year set status = 'CLOSED', closed_by = '"
                + annual.secretary + "', closed_at = now() where starts_on = '" + YEAR + "'");
        assertThat(yearStatus(annual, YEAR)).isEqualTo("OPEN");
    }

    // ---- Earlier financial years (SOC-200) ---------------------------------------------------------------

    @Test
    void earlierFinancialYearsCanStillBeAddedAndClosedAfterALaterClose() throws Exception {
        Fixture f = fixture("ANNUAL");
        long year = period(f, 0);
        close(f, year);
        UUID request = raise(f, yearClose(YEAR), "year");
        send(REQUESTS + "/" + request + "/approve", f.society, f.auditor, "AUDITOR", "approve", null)
                .andExpect(status().isOk());

        addYear(f.society, YEAR.minusYears(1), "ANNUAL");
        long imported = period(f, 0);
        assertThat(imported).isNotEqualTo(year);
        assertThat(statuses(f)).isEqualTo("OPEN,CLOSED,OPEN");
        inSociety(f.society, () -> jdbc.update(ordinaryJournal(f.society, imported, YEAR.minusDays(1), "history"))
                + jdbc.update(lines(f.society, "history")));
        close(f, imported);
        UUID importedYear = raise(f, yearClose(YEAR.minusYears(1)), "imported-year");
        send(REQUESTS + "/" + importedYear + "/approve", f.society, f.auditor, "AUDITOR", "approve-imported", null)
                .andExpect(status().isOk());
    }

    // ---- Isolation -----------------------------------------------------------------------------------------

    @Test
    void societiesCannotCloseReopenOrAdjustEachOthersPeriodsAndMissingContextFailsClosed() throws Exception {
        Fixture a = fixture("ANNUAL");
        Fixture b = fixture("ANNUAL");
        long periodB = period(b, 0);
        String reason = "{\"reason\":\"Cross\"}";

        // B's period is unknown to A in every state it can be in.
        notFound(step(a, periodB, "start-close", a.treasurer, "TREASURER"));
        step(b, periodB, "start-close", b.treasurer, "TREASURER").andExpect(status().isOk());
        notFound(step(a, periodB, "confirm-close", a.secretary, "SECRETARY"));
        notFound(send(PERIODS + periodB + "/reject-close", a.society, a.secretary, "SECRETARY", "x", reason));
        step(b, periodB, "confirm-close", b.secretary, "SECRETARY").andExpect(status().isOk());
        raiseRefused(a, reopen(periodB, "Cross"), 404, "not found");
        UUID requestB = raise(b, reopen(periodB, "Own"), "reopen");
        for (String decision : List.of("approve", "reject")) {
            notFound(send(REQUESTS + "/" + requestB + "/" + decision, a.society, a.auditor, "AUDITOR", decision, reason));
        }
        // Idempotency keys are per society: A can use one that B has used.
        String key = text(b.society, "select min(idempotency_key) from accounting_period_event");
        send(PERIODS + period(a, 0) + "/start-close", a.society, a.treasurer, "TREASURER", key, null)
                .andExpect(status().isOk());

        // An adjustment lands in the caller's own ledger, on the caller's own account.
        adjust(a, adjustment(YEAR, "Mine", 250), "mine").andExpect(status().isCreated());
        assertThat(count(a.society, "ledger_transaction", "true")).isEqualTo(1);
        assertThat(count(b.society, "ledger_transaction", "true")).isZero();

        for (Object context : new Object[] {a.society, null, "not-a-uuid"}) {
            assertThat(count(context, "accounting_period_event", "tenant_id = '" + b.society + "'")).isZero();
            for (String sql : List.of(startSql(periodB, a.treasurer), reopenSql(periodB, b.treasurer),
                    "update accounting_financial_year set status = 'CLOSED', closed_by = gen_random_uuid(), "
                            + "closed_at = now() where tenant_id = '" + b.society + "'")) {
                assertThat(inSociety(context, () -> jdbc.update(sql))).as(sql).isZero();
            }
            sqlFails(context, "42501", "insert into accounting_period_event(tenant_id, action, idempotency_key) "
                    + "values ('" + b.society + "', 'PERIOD_CLOSED', 'cross')");
        }
        assertThat(statuses(b)).isEqualTo("CLOSED,OPEN");

        // A request without the society's membership never reaches the service.
        mvc.perform(post(PERIODS + periodB + "/start-close").with(actor(b.society, a.treasurer, "TREASURER"))
                        .header("Idempotency-Key", "foreign-member"))
                .andExpect(status().isForbidden());
        mvc.perform(post(ADJUSTMENTS).header("Idempotency-Key", "anonymous")
                        .contentType(MediaType.APPLICATION_JSON).content(adjustment(YEAR, "Anonymous", 1)))
                .andExpect(status().is4xxClientError());
        assertThat(count(b.society, "ledger_transaction", "true")).isZero();
    }

    // ---- Helpers --------------------------------------------------------------------------------------------

    private record Fixture(UUID society, UUID treasurer, UUID secretary, UUID auditor) {}

    /** A society with last year's and this year's periods, or one 30-day manual period in last year. */
    private Fixture fixture(String mode) {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                        "Close Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", mode))
                .getId();
        if (mode.equals("MANUAL")) {
            inSociety(society, () -> jdbc.update(insertPeriod(society, YEAR, YEAR.plusDays(29))));
        } else {
            addYear(society, YEAR, mode);
        }
        return new Fixture(society, member(society), member(society), member(society));
    }

    private void addYear(UUID society, LocalDate yearStart, String mode) {
        inSociety(society, () -> jdbc.update("insert into accounting_period(tenant_id, starts_on, ends_on, origin) "
                + "select ?, starts_on, ends_on, 'GENERATED' from accounting_period_ranges(?, ?)", society, yearStart, mode));
    }

    private UUID member(UUID society) {
        UUID user = UUID.randomUUID();
        jdbc.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                user, "close-it-" + user, new byte[] {1});
        inSociety(society, () -> jdbc.update("insert into society_membership (id, tenant_id, identity_id, "
                        + "membership_type, status, authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(), society, user));
        return user;
    }

    private static RequestPostProcessor actor(UUID society, UUID user, String role) {
        return jwt().jwt(token -> token
                        .subject("close-it-" + user)
                        .claim("tenantId", society.toString())
                        .claim("userId", user.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private ResultActions send(String path, UUID society, UUID user, String role, String key, String body)
            throws Exception {
        var request = post(path).with(actor(society, user, role)).header("Idempotency-Key", key);
        return mvc.perform(body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** A close step with a fresh idempotency key. */
    private ResultActions step(Fixture f, long period, String step, UUID user, String role) throws Exception {
        return send(PERIODS + period + "/" + step, f.society, user, role, UUID.randomUUID().toString(), null);
    }

    private void close(Fixture f, long period) throws Exception {
        step(f, period, "start-close", f.treasurer, "TREASURER").andExpect(status().isOk());
        step(f, period, "confirm-close", f.secretary, "SECRETARY").andExpect(status().isOk());
    }

    private ResultActions adjust(Fixture f, String body, String key) throws Exception {
        return send(ADJUSTMENTS, f.society, f.treasurer, "TREASURER", key, body);
    }

    private UUID raise(Fixture f, String body, String key) throws Exception {
        return UUID.fromString(read(send(REQUESTS, f.society, f.treasurer, "TREASURER", key, body)
                        .andExpect(status().isCreated()))
                .get("id").asText());
    }

    private UUID raiseReopen(Fixture f, long period, String key) throws Exception {
        return raise(f, reopen(period, "Correction"), key);
    }

    private void raiseRefused(Fixture f, String body, int expected, String detail) throws Exception {
        send(REQUESTS, f.society, f.treasurer, "TREASURER", UUID.randomUUID().toString(), body)
                .andExpect(status().is(expected))
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.detail").value(containsString(detail)));
    }

    private static void refused(ResultActions result, String detail) throws Exception {
        result.andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-ACCOUNTING-PERIOD"))
                .andExpect(jsonPath("$.detail").value(containsString(detail)));
    }

    private static void notFound(ResultActions result) throws Exception {
        result.andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-ACCOUNTING-PERIOD"));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static String reopen(long period, String reason) {
        return "{\"kind\":\"REOPEN\",\"periodId\":" + period + ",\"reason\":\"" + reason + "\"}";
    }

    private static String yearClose(LocalDate yearStart) {
        return "{\"kind\":\"FINANCIAL_YEAR_CLOSE\",\"financialYear\":" + yearStart.getYear() + "}";
    }

    private static String adjustment(LocalDate date, String reason, long amount) {
        return journal(date, reason, line("5000", amount, 0) + "," + line("1000", 0, amount));
    }

    private static String journal(LocalDate date, String reason, String lines) {
        return "{\"date\":\"" + date + "\",\"reason\":\"" + reason + "\",\"lines\":[" + lines + "]}";
    }

    private static String line(String account, long debit, long credit) {
        return "{\"accountCode\":\"" + account + "\",\"debitMinor\":" + debit + ",\"creditMinor\":" + credit + "}";
    }

    private void postAdjustment(Fixture f, String key) {
        adjustments.post(f.society, f.treasurer, YEAR, "Correction",
                List.of(new JournalLine("5000", 300, 0, null), new JournalLine("1000", 0, 300, null)), key);
    }

    private UUID approvedPayout(Fixture f, LocalDate date) throws Exception {
        UUID vendor = inSociety(f.society, () -> VendorTestData.vendorWithBankAccount(jdbc, f.society, "Vendor 42"));
        String body = "{\"vendorId\":\"" + vendor + "\",\"payoutDate\":\"" + date
                + "\",\"baseAmountMinor\":100000,\"gstInputTaxMinor\":18000,\"tdsWithheldMinor\":2000}";
        String id = read(send("/api/v1/payouts", f.society, f.treasurer, "TREASURER", "payout", body)
                        .andExpect(status().isCreated()))
                .get("id").asText();
        // SOC-50: approval names the version it approves; a new payout is at version 0.
        mvc.perform(post("/api/v1/payouts/" + id + "/approve").with(actor(f.society, f.secretary, "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "approve-payout").header("If-Match", "\"0\""))
                .andExpect(status().isOk());
        return UUID.fromString(id);
    }

    /**
     * Runs {@code first} and keeps its transaction open while {@code second} runs on another connection, checks
     * that the second really waits for a lock, then commits the first. Returns how the second failed, or null.
     */
    private Throwable whileUncommitted(Runnable first, Runnable second) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<Throwable> outcome = new TransactionTemplate(transactionManager).execute(status -> {
                first.run();
                Future<Throwable> running = executor.submit(() -> catchThrowable(second::run));
                awaitLockWait(running);
                return running;
            });
            return outcome.get(30, TimeUnit.SECONDS);
        }
    }

    private void awaitLockWait(Future<?> running) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (!Boolean.TRUE.equals(asOwnerQuery("select exists (select 1 from pg_stat_activity "
                + "where datname = current_database() and wait_event_type = 'Lock')"))) {
            assertThat(running.isDone()).as("the second transaction finished without waiting").isFalse();
            assertThat(Instant.now()).as("the second transaction never waited").isBefore(deadline);
        }
    }

    private static String startSql(long period, UUID by) {
        return "update accounting_period set status = 'CLOSING', closing_started_by = '" + by
                + "', closing_started_at = now() where id = " + period;
    }

    private static String closeSql(long period, UUID by) {
        return "update accounting_period set status = 'CLOSED', closed_by = '" + by
                + "', closed_at = now() where id = " + period;
    }

    private static String reopenSql(long period, UUID by) {
        return "update accounting_period set status = 'CLOSING', closing_started_by = '" + by
                + "', closing_started_at = now(), closed_by = null, closed_at = null where id = " + period;
    }

    private static String insertPeriod(UUID society, LocalDate startsOn, LocalDate endsOn) {
        return "insert into accounting_period(tenant_id, starts_on, ends_on) values ('" + society + "', '"
                + startsOn + "', '" + endsOn + "')";
    }

    private static String ordinaryJournal(UUID society, long period, LocalDate date, String key) {
        return "insert into ledger_transaction(tenant_id, txn_date, description, source_type, source_ref, "
                + "idempotency_key, period_id, posted_by) values ('" + society + "', '" + date
                + "', 'Test', 'TEST', 'test', '" + key + "', " + period + ", 'test')";
    }

    /** A balanced pair for the journal with this key. */
    private static String lines(UUID society, String key) {
        return "insert into ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor) "
                + "select a.tenant_id, t.id, a.id, case a.code when '5000' then 100 else 0 end, "
                + "case a.code when '1000' then 100 else 0 end from ledger_account a "
                + "join ledger_transaction t on t.tenant_id = a.tenant_id and t.idempotency_key = '" + key + "' "
                + "where a.tenant_id = '" + society + "' and a.code in ('1000', '5000')";
    }

    /** The society's n-th period in date order, starting at 0. */
    private long period(Fixture f, int index) {
        return inSociety(f.society, () -> jdbc.queryForObject(
                "select id from accounting_period order by starts_on offset ? limit 1", Long.class, index));
    }

    private String statuses(Fixture f) {
        return text(f.society, "select string_agg(status, ',' order by starts_on) from accounting_period");
    }

    private String yearStatus(Fixture f, LocalDate yearStart) {
        return text(f.society, "select status from accounting_financial_year where starts_on = '" + yearStart + "'");
    }

    private String actions(Fixture f) {
        return text(f.society, "select string_agg(action, ',' order by id) from accounting_period_event "
                + "where action <> 'PERIOD_CREATED'");
    }

    private int count(Object society, String table, String predicate) {
        return inSociety(society, () -> jdbc.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    private String text(UUID society, String sql) {
        return inSociety(society, () -> jdbc.queryForObject(sql, String.class));
    }

    private void sqlFails(Object society, String state, String sql) {
        assertThatThrownBy(() -> inSociety(society, () -> jdbc.update(sql)))
                .as(sql)
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(failure -> ((SQLException) failure).getSQLState())
                .isEqualTo(state);
    }

    /** Direct SQL as the runtime role, refused by a trigger with this message. */
    private void guardRefuses(Fixture f, String message, String sql) {
        assertThatThrownBy(() -> inSociety(f.society, () -> jdbc.update(sql)))
                .as(sql)
                .rootCause()
                .isInstanceOf(SQLException.class)
                .hasMessageContaining(message)
                .extracting(failure -> ((SQLException) failure).getSQLState())
                .isEqualTo("23514");
    }

    private <T> T inSociety(Object society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class,
                    society == null ? "" : society.toString());
            return work.get();
        });
    }

    private void asOwner(String... statements) throws SQLException {
        try (Connection owner = owner(); var sql = owner.createStatement()) {
            for (String statement : statements) {
                sql.execute(statement);
            }
        }
    }

    private void asOwnerWithoutTriggers(String... statements) throws SQLException {
        try (Connection owner = owner(); var sql = owner.createStatement()) {
            sql.execute("set session_replication_role = replica");
            for (String statement : statements) {
                sql.execute(statement);
            }
        }
    }

    private Object asOwnerQuery(String query) {
        try (Connection owner = owner(); var sql = owner.createStatement(); var result = sql.executeQuery(query)) {
            result.next();
            return result.getObject(1);
        } catch (SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private Connection owner() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }
}
