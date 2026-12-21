package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import com.societix.treasury.domain.ProviderPayoutConfirmation;
import com.societix.treasury.internal.AccountingPeriodJob;
import com.societix.treasury.internal.AccountingPeriodService;
import com.societix.treasury.internal.PayoutService;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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

/**
 * SOC-100 part 2A acceptance tests. Every statement runs as the application's runtime role with
 * {@code app.tenant_id} set per transaction. The numbers are the plan's test numbers
 * ({@code docs/delivery/tasks/SOC-100-accounting-periods.md}).
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AccountingPeriodIT {

    private static final String PERIODS = "/api/v1/accounting-periods";
    private static final String REQUESTS = "/api/v1/accounting-period-requests";
    private static final List<String> TABLES = List.of(
            "accounting_period", "accounting_financial_year", "accounting_period_policy",
            "accounting_period_request", "accounting_period_event");

    /** 1 April of the financial year in which the test runs. */
    private static final LocalDate YEAR =
            AccountingCalendar.financialYearStart(AccountingCalendar.today(Clock.systemUTC()));

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired JsonMapper jsonMapper;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SocietyOnboardingService onboarding;
    @Autowired AccountingPeriodService periodService;
    @Autowired AccountingPeriodRepository periodRepository;
    @Autowired PayoutService payouts;
    @Autowired TenantSql tenantSql;
    @Autowired OutboxWriter outbox;

    // ---- 1 and 2: onboarding -------------------------------------------------------------------

    @Test
    void onboardingCreatesTwelveContiguousMonthlyPeriodsForCurrentFinancialYear() {
        UUID society = society(null);

        assertThat(periods(society)).containsExactlyElementsOf(months(YEAR));
        assertThat(count(society, "accounting_period", "status = 'OPEN' and origin = 'GENERATED'")).isEqualTo(12);
        assertThat(text(society, "select effective_from || ' ' || mode from accounting_period_policy"))
                .isEqualTo(YEAR + " MONTHLY");
        assertThat(count(society, "accounting_financial_year", "status = 'OPEN' and starts_on = '" + YEAR + "'"))
                .isEqualTo(1);
        assertThat(count(society, "accounting_period_event", "action = 'PERIOD_CREATED' and actor_id is null"))
                .isEqualTo(12);
        assertThat(text(society, "select jsonb_array_length(payload -> 'periods') || ' ' || (payload ->> 'origin') "
                        + "from outbox where event_type = 'treasury.period.created'"))
                .isEqualTo("12 GENERATED");
    }

    /** The plan's fixed example, 2 December 2026, and both kinds of February, through the shared SQL calendar. */
    @Test
    void generatedRangesFollowTheFinancialYearInNormalAndLeapYears() {
        assertThat(ranges("2026-12-02", "MONTHLY"))
                .hasSize(12)
                .startsWith("2026-04-01..2026-04-30")
                .contains("2027-02-01..2027-02-28")
                .endsWith("2027-03-01..2027-03-31");
        assertThat(ranges("2028-02-29", "MONTHLY")).contains("2028-02-01..2028-02-29");
        assertThat(ranges("2027-03-31", "ANNUAL")).containsExactly("2026-04-01..2027-03-31");
        assertThat(ranges("2027-04-01", "ANNUAL")).containsExactly("2027-04-01..2028-03-31");
        assertThat(ranges("2026-12-02", "MANUAL")).isEmpty();
    }

    @Test
    void onboardingWithAnnualModeCreatesOneFinancialYearPeriod() {
        UUID society = society("ANNUAL");

        assertThat(periods(society)).containsExactly(range(YEAR, YEAR.plusYears(1).minusDays(1)));
        assertThat(count(society, "accounting_period", "status = 'OPEN'")).isEqualTo(1);
    }

    @Test
    void manualModeCreatesNoPeriods() {
        UUID society = society("MANUAL");

        assertThat(periods(society)).isEmpty();
        assertThat(text(society, "select mode from accounting_period_policy")).isEqualTo("MANUAL");
    }

    // ---- 3 to 5: manual periods ----------------------------------------------------------------

    @Test
    void manualCreateAndEditRequireDifferentSecretaryApproval() throws Exception {
        Fixture f = fixture("MANUAL");
        LocalDate june = LocalDate.of(YEAR.getYear(), 6, 30);
        LocalDate july = LocalDate.of(YEAR.getYear(), 7, 31);

        JsonNode request = raise(f, manualCreate(YEAR, june), "create-1");
        String approve = REQUESTS + "/" + request.get("id").asText() + "/approve";
        assertThat(request.get("status").asText()).isEqualTo("PENDING");
        assertThat(periods(f.society())).isEmpty();

        // The maker is compared by user id, so holding SECRETARY as well does not help.
        send(approve, f, f.treasurer(), "SECRETARY", "self", null)
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-ACCOUNTING-PERIOD"));
        send(approve, f, member(f.society()), "TREASURER", "other-treasurer", null).andExpect(status().isForbidden());
        assertThat(periods(f.society())).isEmpty();

        JsonNode approved = approve(f, request, "approve-1");
        assertThat(approved.get("status").asText()).isEqualTo("APPROVED");
        assertThat(periods(f.society())).containsExactly(range(YEAR, june));
        long periodId = approved.get("periodId").asLong();

        // Repeating the same approval returns the same result; a new key or decision is a conflict.
        assertThat(approve(f, request, "approve-1")).isEqualTo(approved);
        send(approve, f, f.secretary(), "SECRETARY", "approve-again", null).andExpect(status().isConflict());

        JsonNode edit = raise(f, manualEdit(periodId, july), "edit-1");
        assertThat(periods(f.society())).containsExactly(range(YEAR, june));
        send(REQUESTS + "/" + edit.get("id").asText() + "/approve", f, f.treasurer(), "SECRETARY", "self-edit", null)
                .andExpect(status().isConflict());
        approve(f, edit, "approve-edit");
        assertThat(periods(f.society())).containsExactly(range(YEAR, july));

        assertThat(text(f.society(), "select string_agg(action || ':' || (actor_id = '" + f.treasurer()
                        + "')::text, ',' order by id) from accounting_period_event"))
                .isEqualTo("REQUEST_RAISED:true,PERIOD_CREATED:false,REQUEST_APPROVED:false,"
                        + "REQUEST_RAISED:true,PERIOD_EDITED:false,REQUEST_APPROVED:false");
        assertThat(count(f.society(), "outbox", "event_type = 'treasury.period.request-raised'")).isEqualTo(2);
        assertThat(count(f.society(), "outbox", "event_type = 'treasury.period.request-decided'")).isEqualTo(2);
        assertThat(count(f.society(), "outbox", "event_type = 'treasury.period.created'")).isEqualTo(1);
    }

    @Test
    void rejectedRequestChangesNothingAndKeepsItsReason() throws Exception {
        Fixture f = fixture("MANUAL");
        JsonNode request = raise(f, manualCreate(YEAR, YEAR.plusDays(29)), "create");
        String reject = REQUESTS + "/" + request.get("id").asText() + "/reject";

        send(reject, f, f.secretary(), "SECRETARY", "no-reason", "{\"reason\":\" \"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        send(reject, f, f.treasurer(), "SECRETARY", "self", "{\"reason\":\"Mine\"}").andExpect(status().isConflict());
        send(reject, f, f.secretary(), "SECRETARY", "reject", "{\"reason\":\"Use whole quarters\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.decisionReason").value("Use whole quarters"));
        // A retry with the same reason, whatever the space around it, returns the first result.
        for (String same : List.of("Use whole quarters", "  Use whole quarters\\n")) {
            send(reject, f, f.secretary(), "SECRETARY", "reject", "{\"reason\":\"" + same + "\"}")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.decisionReason").value("Use whole quarters"));
        }
        send(reject, f, f.secretary(), "SECRETARY", "reject", "{\"reason\":\"Another reason\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-ACCOUNTING-PERIOD"));
        assertThat(text(f.society(), "select decision_reason from accounting_period_request"))
                .isEqualTo("Use whole quarters");
        send(REQUESTS + "/" + request.get("id").asText() + "/approve", f, f.secretary(), "SECRETARY", "late", null)
                .andExpect(status().isConflict());
        assertThat(periods(f.society())).isEmpty();
    }

    @Test
    void manualPeriodOverlapAndGapAreRejected() throws Exception {
        Fixture f = fixture("MANUAL");
        LocalDate firstEnd = YEAR.plusMonths(3).minusDays(1);
        approve(f, raise(f, manualCreate(YEAR, firstEnd), "first"), "approve-first");

        raiseRejected(f, manualCreate(firstEnd, firstEnd.plusDays(20)), 409, "overlaps");
        raiseRejected(f, manualCreate(firstEnd.plusDays(2), firstEnd.plusDays(20)), 409, "gap");
        raiseRejected(f, manualCreate(firstEnd.plusDays(1), YEAR.plusYears(1)), 400, "financial year");

        // Two requests can be valid when raised; the second is checked again when it is approved.
        LocalDate nextStart = firstEnd.plusDays(1);
        JsonNode winner = raise(f, manualCreate(nextStart, nextStart.plusDays(9)), "winner");
        JsonNode loser = raise(f, manualCreate(nextStart, nextStart.plusDays(19)), "loser");
        approve(f, winner, "approve-winner");
        send(REQUESTS + "/" + loser.get("id").asText() + "/approve", f, f.secretary(), "SECRETARY", "x", null)
                .andExpect(status().isConflict());

        sqlFails(f.society(), "23P01", insertPeriod(f.society(), firstEnd.minusDays(5), firstEnd.minusDays(1)));
        sqlFails(f.society(), "23514", insertPeriod(f.society(), nextStart.plusDays(11), nextStart.plusDays(12)));
        sqlFails(f.society(), "23514", insertPeriod(f.society(), YEAR.plusYears(1).minusDays(1), YEAR.plusYears(1)));
        assertThat(periods(f.society())).hasSize(2);
    }

    @Test
    void firstManualPeriodStartsOnFirstAprilAndEarlierYearsStayPossible() throws Exception {
        Fixture f = fixture("MANUAL");
        LocalDate july = YEAR.plusMonths(3);
        LocalDate lastYear = YEAR.minusYears(1);

        // Starting later would leave dates that the API could never cover.
        raiseRejected(f, manualCreate(july, july.plusMonths(3).minusDays(1)), 409, "must start on " + YEAR);
        raiseRejected(f, manualCreate(YEAR.plusDays(1), july), 409, "must start on " + YEAR);
        raiseRejected(f, manualCreate(lastYear.plusMonths(3), YEAR.minusDays(1)), 409, "must start on " + lastYear);
        assertThat(count(f.society(), "accounting_period_request", "true")).isZero();
        createManual(f, YEAR, july.minusDays(1), "first");

        // Later periods follow the latest one, on any date.
        createManual(f, july, july.plusDays(9), "second");
        raiseRejected(f, manualCreate(lastYear, YEAR.minusDays(1)), 409, "overlaps");

        // SOC-200 imports earlier years directly, and may split them on any date too.
        inSociety(f.society(), () -> {
            jdbc.update(insertPeriod(f.society(), lastYear.plusMonths(3), YEAR.minusDays(1)));
            return jdbc.update(insertPeriod(f.society(), lastYear, lastYear.plusMonths(3).minusDays(1)));
        });
        assertThat(periods(f.society())).containsExactly(
                range(lastYear, lastYear.plusMonths(3).minusDays(1)),
                range(lastYear.plusMonths(3), YEAR.minusDays(1)),
                range(YEAR, july.minusDays(1)),
                range(july, july.plusDays(9)));
    }

    @Test
    void manualPeriodsNeedManualModeForTheirFinancialYear() throws Exception {
        Fixture f = fixture("ANNUAL");
        LocalDate nextYear = YEAR.plusYears(1);

        raiseRejected(f, manualCreate(nextYear, nextYear.plusDays(30)), 409, "MANUAL");
        raiseRejected(f, manualEdit(firstPeriod(f.society()), YEAR.plusDays(30)), 409, "open manual period");
    }

    @Test
    void manualEditMovesTheBoundaryBetweenTwoOpenPeriodsBothWays() throws Exception {
        Fixture f = fixture("MANUAL");
        LocalDate end = YEAR.plusMonths(2).minusDays(1);
        long first = createManual(f, YEAR, YEAR.plusMonths(1).minusDays(1), "a");
        createManual(f, YEAR.plusMonths(1), end, "b");

        for (LocalDate boundary : List.of(YEAR.plusDays(40), YEAR.plusDays(9))) {
            approve(f, raise(f, manualEdit(first, boundary), "edit-" + boundary), "approve-" + boundary);
            assertThat(periods(f.society())).containsExactly(range(YEAR, boundary), range(boundary.plusDays(1), end));
        }
        raiseRejected(f, manualEdit(first, end), 409, "swallow");

        setStatus(f.society(), first, "CLOSING");
        raiseRejected(f, manualEdit(first, YEAR.plusDays(12)), 409, "open manual period");
    }

    @Test
    void manualEditThatOrphansAPostingIsRejected() throws Exception {
        Fixture f = fixture("MANUAL");
        LocalDate end = YEAR.plusMonths(1).minusDays(1);
        long first = createManual(f, YEAR, end, "a");
        JsonNode pending = raise(f, manualEdit(first, YEAR.plusDays(9)), "before-posting");
        post(f.society(), first, YEAR.plusDays(20), "ORDINARY", "late-in-period");

        send(REQUESTS + "/" + pending.get("id").asText() + "/approve", f, f.secretary(), "SECRETARY", "x", null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("posting outside")));
        raiseRejected(f, manualEdit(first, YEAR.plusDays(19)), 409, "posting outside");
        sqlFails(f.society(), "23514",
                "update accounting_period set ends_on = '" + YEAR.plusDays(19) + "' where id = " + first);
        approve(f, raise(f, manualEdit(first, YEAR.plusDays(20)), "keeps-posting"), "approve-keeps");
        assertThat(periods(f.society())).containsExactly(range(YEAR, YEAR.plusDays(20)));
    }

    // ---- 6: the daily job ----------------------------------------------------------------------

    @Test
    void rollingJobCreatesNextFinancialYearFromFirstMarchIdempotently() {
        UUID monthly = society("MONTHLY");
        UUID annual = society("ANNUAL");
        LocalDate nextYear = YEAR.plusYears(1);
        LocalDate march = LocalDate.of(nextYear.getYear(), 3, 1);

        runJobAt(march.minusDays(1) + "T10:00:00Z");
        assertThat(periods(monthly)).hasSize(12);
        assertThat(periods(annual)).hasSize(1);

        // 23:30 UTC on the last day of February is already 1 March in Asia/Kolkata.
        runJobAt(march.minusDays(1) + "T23:30:00Z");
        runJobAt(march + "T10:00:00Z");
        runJobAt(march + "T10:00:00Z");
        assertThat(periods(monthly)).hasSize(24).endsWith(months(nextYear).toArray(String[]::new));
        assertThat(periods(annual)).containsExactly(
                range(YEAR, nextYear.minusDays(1)), range(nextYear, nextYear.plusYears(1).minusDays(1)));
        assertThat(count(monthly, "outbox", "event_type = 'treasury.period.created'")).isEqualTo(2);

        // A missed year is caught up without a gap.
        runJobAt(nextYear.plusYears(2) + "T10:00:00Z");
        assertThat(periods(annual)).hasSize(4);
    }

    @Test
    void jobWarnsOnceWhenManualCoverageIsAboutToEndAndCreatesNothing() throws Exception {
        Fixture f = fixture("MANUAL");
        LocalDate end = YEAR.plusMonths(1).minusDays(1);
        long period = createManual(f, YEAR, end, "only");
        String lowCoverage = "event_type = 'treasury.period.coverage-low' and payload ->> 'periodId' = '" + period + "'";

        runJobAt(end.minusDays(16) + "T10:00:00Z");
        assertThat(count(f.society(), "outbox", lowCoverage)).isZero();
        runJobAt(end.minusDays(15) + "T10:00:00Z");
        runJobAt(end.minusDays(14) + "T10:00:00Z");
        assertThat(count(f.society(), "outbox", lowCoverage + " and payload ->> 'coveredUntil' = '" + end + "'"))
                .isEqualTo(1);
        assertThat(count(f.society(), "accounting_period_event", "action = 'COVERAGE_LOW'")).isEqualTo(1);
        assertThat(periods(f.society())).hasSize(1);
    }

    // ---- 7: mode changes -----------------------------------------------------------------------

    @Test
    void modeSwitchAffectsOnlyFutureFinancialYears() throws Exception {
        Fixture f = fixture("MONTHLY");
        LocalDate nextYear = YEAR.plusYears(1);
        String before = rows(f.society());

        raiseRejected(f, modeChange("MONTHLY"), 409, "already uses");
        JsonNode request = raise(f, modeChange("ANNUAL"), "to-annual");
        assertThat(request.get("effectiveFrom").asText()).isEqualTo(nextYear.toString());
        send(REQUESTS + "/" + request.get("id").asText() + "/approve", f, f.treasurer(), "SECRETARY", "self", null)
                .andExpect(status().isConflict());
        assertThat(approve(f, request, "approve-annual").get("effectiveFrom").asText()).isEqualTo(nextYear.toString());
        assertThat(rows(f.society())).isEqualTo(before);
        send(PERIODS + "/policy", f.society(), f.treasurer(), "TREASURER")
                .andExpect(jsonPath("$.mode").value("MONTHLY"))
                .andExpect(jsonPath("$.financialYearStart").value(YEAR.toString()))
                .andExpect(jsonPath("$.nextMode").value("ANNUAL"))
                .andExpect(jsonPath("$.nextChangeFrom").value(nextYear.toString()));
        assertThat(count(f.society(), "outbox", "event_type = 'treasury.period.mode-changed' "
                        + "and payload ->> 'fromMode' = 'MONTHLY' and payload ->> 'toMode' = 'ANNUAL'"))
                .isEqualTo(1);

        // Once the job has created next year's periods, a switch lands one year later.
        runJobAt(LocalDate.of(nextYear.getYear(), 3, 2) + "T10:00:00Z");
        assertThat(periods(f.society())).hasSize(13).endsWith(range(nextYear, nextYear.plusYears(1).minusDays(1)));
        assertThat(rows(f.society())).startsWith(before);
        JsonNode later = approve(f, raise(f, modeChange("MONTHLY"), "back-to-monthly"), "approve-monthly");
        assertThat(later.get("effectiveFrom").asText()).isEqualTo(nextYear.plusYears(1).toString());
    }

    @Test
    void leavingManualModeNeedsTheLastPeriodToEndOnThirtyFirstMarch() throws Exception {
        Fixture f = fixture("MANUAL");
        long period = createManual(f, YEAR, YEAR.plusDays(99), "partial");
        raiseRejected(f, modeChange("MONTHLY"), 409, "31 March");

        approve(f, raise(f, manualEdit(period, YEAR.plusYears(1).minusDays(1)), "extend"), "approve-extend");
        JsonNode change = approve(f, raise(f, modeChange("MONTHLY"), "leave-manual"), "approve-leave");
        assertThat(change.get("effectiveFrom").asText()).isEqualTo(YEAR.plusYears(1).toString());

        // With no periods at all the change applies to the current year, which is then generated at once.
        Fixture empty = fixture("MANUAL");
        approve(empty, raise(empty, modeChange("ANNUAL"), "empty"), "approve-empty");
        assertThat(periods(empty.society())).containsExactly(range(YEAR, YEAR.plusYears(1).minusDays(1)));
    }

    // ---- 8 and 10: the posting rule --------------------------------------------------------------

    @Test
    void postingIntoOpenPeriodSucceeds() {
        UUID society = society("MONTHLY");
        LocalDate date = YEAR.plusDays(40);

        for (EntryKind kind : EntryKind.values()) {
            PostingPeriod target = resolve(society, date, kind, PostingSource.USER);
            assertThat(target.redirected()).isFalse();
            post(society, target.periodId(), target.postingDate(), kind.name(), "open-" + kind);
        }
        assertThat(count(society, "ledger_transaction", "txn_date = '" + date + "'")).isEqualTo(2);
        sqlFails(society, "23514", header(society, firstPeriod(society), YEAR, "ADJUSTMENT", null, "no-reason"));
        sqlFails(society, "23514", header(society, firstPeriod(society), YEAR, "ORDINARY", "unexpected", "reason"));
    }

    /** The shared method and the trigger. Part 2B adds test 9 through the adjustments endpoint. */
    @Test
    void sharedMethodAndTriggerAllowOnlyAdjustmentsWhileClosing() {
        UUID society = society("MONTHLY");
        long period = firstPeriod(society);
        setStatus(society, period, "CLOSING");

        assertThatThrownBy(() -> resolve(society, YEAR, EntryKind.ORDINARY, PostingSource.USER))
                .isInstanceOf(AccountingPeriodConflictException.class)
                .hasMessageContaining("only adjustments");
        sqlFails(society, "23514", header(society, period, YEAR, "ORDINARY", null, "ordinary"));
        assertThat(resolve(society, YEAR, EntryKind.ADJUSTMENT, PostingSource.USER).periodId()).isEqualTo(period);
        post(society, period, YEAR, "ADJUSTMENT", "adjustment");
    }

    @Test
    void closedPeriodAndUncoveredDateRejectAllPostings() throws Exception {
        Fixture f = fixture("MONTHLY");
        long period = firstPeriod(f.society());
        setStatus(f.society(), period, "CLOSED");
        LocalDate uncovered = YEAR.minusDays(1);

        for (EntryKind kind : EntryKind.values()) {
            for (LocalDate date : List.of(YEAR, uncovered)) {
                assertThatThrownBy(() -> resolve(f.society(), date, kind, PostingSource.USER))
                        .isInstanceOf(AccountingPeriodConflictException.class);
            }
            String reason = kind == EntryKind.ADJUSTMENT ? "fix" : null;
            sqlFails(f.society(), "23514", header(f.society(), period, YEAR, kind.name(), reason, "closed"));
            // No period covers the date, whichever period the caller names.
            sqlFails(f.society(), "23514", header(f.society(), period + 1, uncovered, kind.name(), reason, "none"));
        }

        // Through the API: a payout dated in a closed period or outside every period cannot execute.
        for (LocalDate date : List.of(YEAR, uncovered)) {
            UUID payout = approvedPayout(f, date);
            mvc.perform(MockPost.to("/api/v1/payouts/" + payout + "/execute")
                            .with(actor(f.society(), f.treasurer(), "TREASURER"))
                            .header("Idempotency-Key", "execute-" + date)
                            .header("If-Match", payoutVersion(f, payout)))
                    .andExpect(status().isConflict());
        }
        assertThat(count(f.society(), "ledger_transaction", "true")).isZero();
    }

    /** R7.5: an event consumer must not lose a posting; a person gets the conflict instead. */
    @Test
    void automatedPostingMovesToTodayWhenItsOwnDateIsNotAccepted() {
        UUID society = society("MONTHLY");
        LocalDate today = AccountingCalendar.today(Clock.systemUTC());
        LocalDate uncovered = YEAR.minusDays(1);

        PostingPeriod moved = resolve(society, uncovered, EntryKind.ORDINARY, PostingSource.AUTOMATED);
        assertThat(moved.redirected()).isTrue();
        assertThat(moved.postingDate()).isEqualTo(today);
        assertThat(moved.valueDate()).isEqualTo(uncovered);
        post(society, moved.periodId(), moved.postingDate(), "ORDINARY", "redirected");

        assertThatThrownBy(() -> resolve(society("MANUAL"), uncovered, EntryKind.ORDINARY, PostingSource.AUTOMATED))
                .isInstanceOf(AccountingPeriodConflictException.class);
    }

    // ---- Journal sealing (review delta 1) --------------------------------------------------------

    @Test
    void committedJournalIsSealedAgainstLaterLines() {
        UUID society = society("MONTHLY");
        UUID journal = post(society, firstPeriod(society), YEAR, "ORDINARY", "sealed");

        assertThatThrownBy(() -> inSociety(society, () -> lines(society, journal, 500)))
                .rootCause()
                .hasMessageContaining("sealed")
                .extracting(failure -> ((SQLException) failure).getSQLState())
                .isEqualTo("23514");
        assertThat(count(society, "ledger_entry", "txn_id = '" + journal + "'")).isEqualTo(2);
    }

    /** A savepoint gives the header's row a sub-transaction id, which must still count as the same transaction. */
    @Test
    void linesCanBeAddedInTheCreatingTransactionAcrossSavepoints() throws Exception {
        UUID society = society("MONTHLY");
        long period = firstPeriod(society);
        UUID journal = UUID.randomUUID();
        try (Connection connection = dataSource.getConnection(); var sql = connection.createStatement()) {
            connection.setAutoCommit(false);
            sql.execute("select set_config('app.tenant_id', '" + society + "', true)");
            var headerSavepoint = connection.setSavepoint();
            sql.execute(header(journal, society, period, YEAR, "ORDINARY", null, "savepoint"));
            connection.releaseSavepoint(headerSavepoint);
            sql.execute(linesSql(society, journal, 100));
            var lineSavepoint = connection.setSavepoint();
            sql.execute(linesSql(society, journal, 200));
            connection.releaseSavepoint(lineSavepoint);
            var undone = connection.setSavepoint();
            sql.execute(linesSql(society, journal, 300));
            connection.rollback(undone);
            connection.commit();
        }
        assertThat(count(society, "ledger_entry", "txn_id = '" + journal + "'")).isEqualTo(4);
        assertThatThrownBy(() -> inSociety(society, () -> lines(society, journal, 500)))
                .rootCause()
                .hasMessageContaining("sealed");
    }

    @Test
    void callerCannotChooseTheSealingTransaction() {
        UUID society = society("MONTHLY");
        UUID journal = UUID.randomUUID();
        inSociety(society, () -> {
            jdbc.update(header(journal, society, firstPeriod(society), YEAR, "ORDINARY", null, "spoof"));
            return lines(society, journal, 100);
        });
        assertThat(count(society, "ledger_transaction", "created_in_xact is not null")).isEqualTo(1);
        sqlFails(society, "42501", "update ledger_transaction set created_in_xact = pg_current_xact_id()");
    }

    // ---- Earlier financial years (SOC-200 imports full history later) ------------------------------

    @Test
    void contiguousEarlierFinancialYearsCanBeAddedWithoutTouchingExistingPeriods() {
        UUID society = society("MONTHLY");
        String before = rows(society);
        LocalDate twoYearsBack = YEAR.minusYears(2);
        LocalDate lastYear = YEAR.minusYears(1);

        assertThat(text(society, "select accounting_period_mode('" + society + "', '" + twoYearsBack + "')"))
                .isEqualTo("MONTHLY");
        sqlFails(society, "23514", insertPeriod(society, twoYearsBack, lastYear.minusDays(1)));
        // A range that reaches into the existing year fails, whether it crosses 31 March or not.
        sqlFails(society, "23514", insertPeriod(society, lastYear, YEAR));
        sqlFails(society, "23P01", insertPeriod(society, YEAR.plusDays(5), YEAR.plusDays(10)));
        inSociety(society, () -> {
            for (LocalDate year : List.of(twoYearsBack, lastYear)) {
                jdbc.update("insert into accounting_period(tenant_id, starts_on, ends_on, origin) "
                        + "select ?, starts_on, ends_on, 'GENERATED' "
                        + "from accounting_period_ranges(?, accounting_period_mode(?, ?))", society, year, society, year);
            }
            return null;
        });

        assertThat(periods(society)).hasSize(36).startsWith(months(twoYearsBack).toArray(String[]::new));
        assertThat(rows(society)).startsWith(before);
        assertThat(count(society, "accounting_financial_year", "true")).isEqualTo(3);
        runJobAt(AccountingCalendar.today(Clock.systemUTC()) + "T10:00:00Z");
        assertThat(periods(society)).doesNotHaveDuplicates().startsWith(range(twoYearsBack, twoYearsBack.plusMonths(1).minusDays(1)));
    }

    // ---- Lifecycle guards that part 2B relies on ---------------------------------------------------

    @Test
    void databaseGuardsTheLifecycleAndKeepsHistoryAppendOnly() {
        UUID society = society("ANNUAL");
        long period = firstPeriod(society);
        String update = "update accounting_period set ";
        String where = " where id = " + period;

        sqlFails(society, "23514", update + "status = 'CLOSED', closed_by = gen_random_uuid(), closed_at = now()" + where);
        sqlFails(society, "23514", update + "status = 'CLOSING'" + where);
        sqlFails(society, "23514", update + "ends_on = ends_on - 1" + where);
        sqlFails(society, "42501", update + "origin = 'MANUAL'" + where);
        setStatus(society, period, "CLOSING");
        sqlFails(society, "23514", update + "status = 'CLOSED', closed_by = closing_started_by, closed_at = now()" + where);
        sqlFails(society, "23514", "update accounting_financial_year set status = 'CLOSED', "
                + "closed_by = gen_random_uuid(), closed_at = now()");
        setStatus(society, period, "CLOSED");
        sqlFails(society, "23514", update + "status = 'OPEN', closing_started_by = null, closing_started_at = null, "
                + "closed_by = null, closed_at = null" + where);

        inSociety(society, () -> jdbc.update("update accounting_financial_year set status = 'CLOSED', "
                + "closed_by = gen_random_uuid(), closed_at = now()"));
        sqlFails(society, "23514", update + "status = 'CLOSING', closed_by = null, closed_at = null" + where);

        sqlFails(society, "42501", "update accounting_period_event set reason = 'changed'");
        for (String table : TABLES) {
            sqlFails(society, "42501", "delete from " + table);
        }
    }

    // ---- 16: isolation, and the read API (review delta 2) ------------------------------------------

    @Test
    void societiesCannotReadOrChangeEachOthersPeriodsAndMissingContextFailsClosed() throws Exception {
        Fixture a = fixture("MANUAL");
        Fixture b = fixture("MANUAL");
        long periodA = createManual(a, YEAR, YEAR.plusDays(29), "a");
        long periodB = createManual(b, YEAR, YEAR.plusDays(29), "b");
        String requestB = raise(b, manualEdit(periodB, YEAR.plusDays(39)), "b-edit").get("id").asText();

        for (String table : TABLES) {
            assertThat(count(a.society(), table, "true")).as(table).isPositive();
            assertThat(count(a.society(), table, "tenant_id = '" + b.society() + "'")).as(table).isZero();
            assertThat(count(null, table, "true")).as(table).isZero();
            assertThat(count("not-a-uuid", table, "true")).as(table).isZero();
        }
        // Writes: B's rows are refused under A's context and without any context.
        for (Object context : new Object[] {a.society(), null}) {
            sqlFails(context, "42501", insertPeriod(b.society(), YEAR.plusDays(30), YEAR.plusDays(40)));
            sqlFails(context, "42501", "insert into accounting_financial_year(tenant_id, starts_on) values ('"
                    + b.society() + "', '" + YEAR.plusYears(5) + "')");
            sqlFails(context, "42501", "insert into accounting_period_policy(tenant_id, effective_from, mode) values ('"
                    + b.society() + "', '" + YEAR + "', 'ANNUAL')");
            sqlFails(context, "42501", "insert into accounting_period_event(tenant_id, action) values ('"
                    + b.society() + "', 'PERIOD_EDITED')");
            sqlFails(context, "42501", "insert into accounting_period_request(id, tenant_id, kind, requested_mode, "
                    + "financial_year_start, maker_id, idempotency_key) values (gen_random_uuid(), '" + b.society()
                    + "', 'MODE_CHANGE', 'ANNUAL', '" + YEAR + "', gen_random_uuid(), 'cross')");
            assertThat(inSociety(context, () -> jdbc.update("update accounting_period set ends_on = ends_on + 1 "
                            + "where id = ?", periodB))).isZero();
            assertThat(inSociety(context, () -> jdbc.update("update accounting_financial_year set status = 'CLOSED', "
                            + "closed_by = gen_random_uuid(), closed_at = now() where tenant_id = ?", b.society())))
                    .isZero();
            assertThat(inSociety(context, () -> jdbc.update("update accounting_period_request set status = 'APPROVED', "
                            + "checker_id = gen_random_uuid(), decided_at = now(), decision_idempotency_key = 'x' "
                            + "where id = ?::uuid", requestB))).isZero();
        }

        send(PERIODS + "/" + periodB, a.society(), a.treasurer(), "TREASURER")
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-ACCOUNTING-PERIOD"));
        send(PERIODS, a.society(), a.treasurer(), "TREASURER")
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(periodA));
        for (String decision : List.of("approve", "reject")) {
            send(REQUESTS + "/" + requestB + "/" + decision, a, a.secretary(), "SECRETARY", decision, "{\"reason\":\"x\"}")
                    .andExpect(status().isNotFound());
        }
        send(REQUESTS + "/" + requestB, a.society(), a.treasurer(), "TREASURER")
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"));
        send(REQUESTS + "/" + requestB, b.society(), b.treasurer(), "AUDITOR")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(requestB));
        send(REQUESTS + "/" + requestB, b.society(), b.treasurer(), "OWNER").andExpect(status().isForbidden());
        raiseRejected(a, manualEdit(periodB, YEAR.plusDays(19)), 404, "not found");
        assertThat(periods(b.society())).containsExactly(range(YEAR, YEAR.plusDays(29)));
    }

    @Test
    void periodsAreListedByKeysetPageAndFilters() throws Exception {
        Fixture f = fixture("MONTHLY");
        setStatus(f.society(), firstPeriod(f.society()), "CLOSING");

        JsonNode first = read(list(f, "limit=5"));
        assertThat(first.get("items").size()).isEqualTo(5);
        assertThat(first.get("nextCursor").asText()).isEqualTo(YEAR.plusMonths(4).toString());
        JsonNode second = read(list(f, "limit=7&cursor=" + first.get("nextCursor").asText()));
        assertThat(second.get("items").size()).isEqualTo(7);
        assertThat(second.get("items").get(0).get("startsOn").asText()).isEqualTo(YEAR.plusMonths(5).toString());
        assertThat(second.get("nextCursor").isNull()).isTrue();

        list(f, "status=CLOSING").andExpect(jsonPath("$.items", hasSize(1)));
        list(f, "from=" + YEAR.plusDays(45) + "&to=" + YEAR.plusDays(70)).andExpect(jsonPath("$.items", hasSize(2)));
        list(f, "financialYear=" + YEAR.getYear()).andExpect(jsonPath("$.items", hasSize(12)));
        list(f, "financialYear=" + (YEAR.getYear() + 1)).andExpect(jsonPath("$.items", hasSize(0)));

        for (String invalid : List.of("status=SHUT", "from=yesterday", "from=2026-05-02&to=2026-05-01", "limit=101")) {
            list(f, invalid)
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentType("application/problem+json"));
        }

        long id = firstPeriod(f.society());
        for (String role : List.of("TREASURER", "SECRETARY", "AUDITOR")) {
            send(PERIODS + "/" + id, f.society(), f.treasurer(), role)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.label").value(AccountingCalendar.label(YEAR, YEAR.plusDays(29))))
                    .andExpect(jsonPath("$.financialYearStart").value(YEAR.toString()))
                    .andExpect(jsonPath("$.closingStartedBy").isNotEmpty())
                    .andExpect(jsonPath("$.closedBy").isEmpty());
        }
        for (String path : List.of(PERIODS, PERIODS + "/" + id, PERIODS + "/policy")) {
            send(path, f.society(), f.treasurer(), "OWNER").andExpect(status().isForbidden());
        }
    }

    @Test
    void requestsAreIdempotentAndRejectMalformedInput() throws Exception {
        Fixture f = fixture("MONTHLY");

        JsonNode request = raise(f, modeChange("ANNUAL"), "same-key");
        assertThat(raise(f, modeChange("ANNUAL"), "same-key")).isEqualTo(request);
        assertThat(count(f.society(), "accounting_period_request", "true")).isEqualTo(1);
        assertThat(count(f.society(), "outbox", "event_type = 'treasury.period.request-raised'")).isEqualTo(1);
        send(REQUESTS, f, f.treasurer(), "TREASURER", "same-key", modeChange("MANUAL"))
                .andExpect(status().isConflict());
        // Every other field of a raised request counts as well, including its optional reason.
        Fixture manual = fixture("MANUAL");
        LocalDate end = YEAR.plusDays(29);
        String create = manualCreate(YEAR, end);
        JsonNode first = raise(manual, create, "create");
        String withReason = create.replace("}", ",\"reason\":\" Quarter \"}");
        for (String changed : List.of(manualCreate(YEAR.plusDays(1), end), manualCreate(YEAR, end.plusDays(1)), withReason)) {
            send(REQUESTS, manual, manual.treasurer(), "TREASURER", "create", changed).andExpect(status().isConflict());
        }
        JsonNode reasoned = raise(manual, withReason, "create-with-reason");
        assertThat(raise(manual, create.replace("}", ",\"reason\":\"Quarter\"}"), "create-with-reason"))
                .isEqualTo(reasoned);
        send(REQUESTS, manual, member(manual.society()), "TREASURER", "create", create).andExpect(status().isConflict());
        long period = approve(manual, first, "approve").get("periodId").asLong();
        raise(manual, manualEdit(period, end.plusDays(1)), "edit");
        for (String changed : List.of(manualEdit(period, end.plusDays(2)), manualEdit(period + 1, end.plusDays(1)))) {
            send(REQUESTS, manual, manual.treasurer(), "TREASURER", "edit", changed).andExpect(status().isConflict());
        }
        // A decision key belongs to one decision: not to the opposite one, and not to another request.
        send(REQUESTS + "/" + first.get("id").asText() + "/reject", manual, manual.secretary(), "SECRETARY", "approve",
                        "{\"reason\":\"Changed my mind\"}")
                .andExpect(status().isConflict());
        send(REQUESTS + "/" + reasoned.get("id").asText() + "/approve", manual, manual.secretary(), "SECRETARY",
                        "approve", null)
                .andExpect(status().isConflict());
        send(REQUESTS, f, f.secretary(), "SECRETARY", "wrong-role", modeChange("ANNUAL"))
                .andExpect(status().isForbidden());

        // Part 2B's request kinds exist in the schema but are not operations yet.
        for (String kind : List.of("REOPEN", "FINANCIAL_YEAR_CLOSE")) {
            raiseRejected(f, "{\"kind\":\"" + kind + "\"}", 400, "unsupported value");
        }
        raiseRejected(f, "{\"kind\":\"MODE_CHANGE\"}", 400, "needs mode");
        // A fraction must not be cut down to the ID of a real period.
        raiseRejected(f, manualEdit(firstPeriod(f.society()), YEAR.plusDays(5)).replace(",\"endsOn", ".9,\"endsOn"),
                400, "periodId");
        send(REQUESTS, f, f.treasurer(), "TREASURER", " ", modeChange("ANNUAL")).andExpect(status().isBadRequest());
        mvc.perform(MockPost.to(REQUESTS)
                        .with(actor(f.society(), f.treasurer(), "TREASURER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(modeChange("ANNUAL")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("Idempotency-Key")));
    }

    // ---- 18: SOC-106 end to end --------------------------------------------------------------------

    @Test
    void approvedPayoutExecutesOnceOnboardingPeriodsExist() throws Exception {
        Fixture f = fixture(null);
        LocalDate today = AccountingCalendar.today(Clock.systemUTC());
        UUID payout = approvedPayout(f, today);

        mvc.perform(MockPost.to("/api/v1/payouts/" + payout + "/execute")
                        .with(actor(f.society(), f.treasurer(), "TREASURER"))
                        .header("Idempotency-Key", "execute")
                        .header("If-Match", payoutVersion(f, payout)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("SUBMITTED"));
        var executed = payouts.confirmProviderExecution(
                f.society(), new ProviderPayoutConfirmation(payout, "UTR-1", "event-1", 116_000));

        assertThat(executed.status().name()).isEqualTo("EXECUTED");
        assertThat(count(f.society(), "ledger_transaction t join accounting_period p on p.id = t.period_id",
                        "t.id = '" + executed.ledgerTransactionId() + "' and p.origin = 'GENERATED' "
                                + "and t.entry_kind = 'ORDINARY' and '" + today + "' between p.starts_on and p.ends_on"))
                .isEqualTo(1);
    }

    // ---- Helpers -----------------------------------------------------------------------------------

    private record Fixture(UUID society, UUID treasurer, UUID secretary) {}

    /** Keeps the ledger helper {@link #post} apart from MockMvc's method of the same name. */
    private static final class MockPost {
        static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder to(String path) {
            return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path);
        }
    }

    private Fixture fixture(String mode) {
        UUID society = society(mode);
        return new Fixture(society, member(society), member(society));
    }

    private UUID society(String mode) {
        return onboarding.onboard(new CreateSocietyRequest(
                        "Period Test " + UUID.randomUUID(), "1 Test Road, Pune", "MH", mode))
                .getId();
    }

    private UUID member(UUID society) {
        UUID user = UUID.randomUUID();
        jdbc.update("insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                user, "period-it-" + user, new byte[] {1});
        inSociety(society, () -> jdbc.update("insert into society_membership (id, tenant_id, identity_id, "
                        + "membership_type, status, authorization_version) values (?, ?, ?, 'RESIDENT', 'APPROVED', 1)",
                UUID.randomUUID(), society, user));
        return user;
    }

    private RequestPostProcessor actor(UUID society, UUID user, String role) {
        return jwt().jwt(token -> token
                        .subject("period-it-" + user)
                        .claim("tenantId", society.toString())
                        .claim("userId", user.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private ResultActions send(String path, UUID society, UUID user, String role) throws Exception {
        return mvc.perform(get(path).with(actor(society, user, role)));
    }

    private ResultActions send(String path, Fixture f, UUID user, String role, String key, String body)
            throws Exception {
        var request = MockPost.to(path).with(actor(f.society(), user, role)).header("Idempotency-Key", key);
        return mvc.perform(body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions list(Fixture f, String query) throws Exception {
        return send(PERIODS + "?" + query, f.society(), f.treasurer(), "TREASURER");
    }

    private JsonNode raise(Fixture f, String body, String key) throws Exception {
        return read(send(REQUESTS, f, f.treasurer(), "TREASURER", key, body).andExpect(status().isCreated()));
    }

    private void raiseRejected(Fixture f, String body, int expected, String detail) throws Exception {
        send(REQUESTS, f, f.treasurer(), "TREASURER", UUID.randomUUID().toString(), body)
                .andExpect(status().is(expected))
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.detail").value(containsString(detail)));
    }

    private JsonNode approve(Fixture f, JsonNode request, String key) throws Exception {
        return read(send(REQUESTS + "/" + request.get("id").asText() + "/approve", f, f.secretary(), "SECRETARY", key, null)
                .andExpect(status().isOk()));
    }

    private long createManual(Fixture f, LocalDate startsOn, LocalDate endsOn, String key) throws Exception {
        return approve(f, raise(f, manualCreate(startsOn, endsOn), key), "approve-" + key).get("periodId").asLong();
    }

    private JsonNode read(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static String modeChange(String mode) {
        return "{\"kind\":\"MODE_CHANGE\",\"mode\":\"" + mode + "\"}";
    }

    private static String manualCreate(LocalDate startsOn, LocalDate endsOn) {
        return "{\"kind\":\"MANUAL_CREATE\",\"startsOn\":\"" + startsOn + "\",\"endsOn\":\"" + endsOn + "\"}";
    }

    private static String manualEdit(long periodId, LocalDate endsOn) {
        return "{\"kind\":\"MANUAL_EDIT\",\"periodId\":" + periodId + ",\"endsOn\":\"" + endsOn + "\"}";
    }

    private UUID approvedPayout(Fixture f, LocalDate date) throws Exception {
        UUID vendorId = inSociety(f.society(),
                () -> VendorTestData.vendorWithBankAccount(jdbc, f.society(), "vendor-42"));
        String body = "{\"vendorId\":\"" + vendorId + "\",\"payoutDate\":\"" + date
                + "\",\"baseAmountMinor\":100000,\"gstInputTaxMinor\":18000,\"tdsWithheldMinor\":2000}";
        JsonNode payout = read(send("/api/v1/payouts", f, f.treasurer(), "TREASURER", "payout-" + date, body)
                .andExpect(status().isCreated()));
        UUID payoutId = UUID.fromString(payout.get("id").asText());
        mvc.perform(MockPost.to("/api/v1/payouts/" + payoutId + "/approve")
                        .with(actor(f.society(), f.secretary(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "approve-payout-" + date)
                        .header("If-Match", payoutVersion(f, payoutId)))
                .andExpect(status().isOk());
        return payoutId;
    }

    /** SOC-50: payout commands take the payout's current version in {@code If-Match}. */
    private String payoutVersion(Fixture f, UUID payoutId) {
        return Long.toString(inSociety(f.society(), () -> jdbc.queryForObject(
                "select version from vendor_payout where id = ?", Long.class, payoutId)));
    }

    private void runJobAt(String instant) {
        new AccountingPeriodJob(tenantSql, periodRepository, outbox, jsonMapper, transactionManager,
                        Clock.fixed(Instant.parse(instant), ZoneOffset.UTC))
                .runDueWork();
    }

    private PostingPeriod resolve(UUID society, LocalDate date, EntryKind kind, PostingSource source) {
        return inSociety(society, () -> periodService.resolveForPosting(society, date, kind, source));
    }

    /** Fixture for the statuses that part 2B's endpoints will set. The actors differ, as the guard requires. */
    private void setStatus(UUID society, long period, String status) {
        inSociety(society, () -> {
            if ("OPEN".equals(text(society, "select status from accounting_period where id = " + period))) {
                jdbc.update("update accounting_period set status = 'CLOSING', closing_started_by = gen_random_uuid(), "
                        + "closing_started_at = now() where id = ?", period);
            }
            if ("CLOSED".equals(status)) {
                jdbc.update("update accounting_period set status = 'CLOSED', closed_by = gen_random_uuid(), "
                        + "closed_at = now() where id = ?", period);
            }
            return null;
        });
    }

    private UUID post(UUID society, long period, LocalDate date, String kind, String key) {
        UUID journal = UUID.randomUUID();
        inSociety(society, () -> {
            jdbc.update(header(journal, society, period, date, kind, kind.equals("ADJUSTMENT") ? "Correction" : null, key));
            return lines(society, journal, 100);
        });
        return journal;
    }

    private static String header(UUID society, long period, LocalDate date, String kind, String reason, String key) {
        return header(UUID.randomUUID(), society, period, date, kind, reason, key);
    }

    private static String header(
            UUID journal, UUID society, long period, LocalDate date, String kind, String reason, String key) {
        return "insert into ledger_transaction(id, tenant_id, txn_date, description, source_type, source_ref, "
                + "idempotency_key, period_id, posted_by, entry_kind, adjustment_reason, created_in_xact) values ('"
                + journal + "', '" + society + "', '" + date + "', 'Test', 'TEST', 'test', '" + key + "', " + period
                + ", 'test', '" + kind + "', " + (reason == null ? "null" : "'" + reason + "'") + ", '3')";
    }

    private int lines(UUID society, UUID journal, long amount) {
        return jdbc.update(linesSql(society, journal, amount));
    }

    /** A balanced pair. */
    private static String linesSql(UUID society, UUID journal, long amount) {
        return "insert into ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor) "
                + "select tenant_id, '" + journal + "', id, case code when '5000' then " + amount + " else 0 end, "
                + "case code when '1000' then " + amount + " else 0 end from ledger_account "
                + "where tenant_id = '" + society + "' and code in ('1000', '5000')";
    }

    private static String insertPeriod(UUID society, LocalDate startsOn, LocalDate endsOn) {
        return "insert into accounting_period(tenant_id, starts_on, ends_on) values ('" + society + "', '"
                + startsOn + "', '" + endsOn + "')";
    }

    private List<String> ranges(String date, String mode) {
        return jdbc.queryForList("select starts_on || '..' || ends_on from accounting_period_ranges("
                + "accounting_financial_year_start(?::date), ?) order by starts_on", String.class, date, mode);
    }

    private static String range(LocalDate startsOn, LocalDate endsOn) {
        return startsOn + ".." + endsOn;
    }

    private static List<String> months(LocalDate yearStart) {
        return java.util.stream.IntStream.range(0, 12)
                .mapToObj(yearStart::plusMonths)
                .map(start -> range(start, start.plusMonths(1).minusDays(1)))
                .toList();
    }

    private List<String> periods(UUID society) {
        return inSociety(society, () -> jdbc.queryForList(
                "select starts_on || '..' || ends_on from accounting_period order by starts_on", String.class));
    }

    /** Complete rows in creation order, to prove that existing periods did not change at all. */
    private String rows(UUID society) {
        return text(society, "select string_agg(to_jsonb(p)::text, ',' order by id) from accounting_period p");
    }

    private long firstPeriod(UUID society) {
        return inSociety(society, () -> jdbc.queryForObject(
                "select id from accounting_period order by starts_on limit 1", Long.class));
    }

    private int count(Object society, String table, String predicate) {
        return inSociety(society, () -> jdbc.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    private String text(UUID society, String sql) {
        return inSociety(society, () -> jdbc.queryForObject(sql, String.class));
    }

    private void sqlFails(Object society, String state, String sql) {
        ThrowingCallable work = () -> inSociety(society, () -> jdbc.update(sql));
        assertThatThrownBy(work)
                .as(sql)
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(failure -> ((SQLException) failure).getSQLState())
                .isEqualTo(state);
    }

    private <T> T inSociety(Object society, Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class,
                    society == null ? "" : society.toString());
            return work.get();
        });
    }
}
