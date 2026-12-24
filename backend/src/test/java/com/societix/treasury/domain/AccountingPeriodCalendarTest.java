package com.societix.treasury.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.society.domain.AccountingPeriodMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** SOC-100 part 2A, plan test 19 (AC-1, AC-3). */
class AccountingPeriodCalendarTest {

    @Test
    void financialYearRunsFromAprilToMarch() {
        assertThat(AccountingCalendar.financialYearStart(date("2026-12-02"))).isEqualTo("2026-04-01");
        assertThat(AccountingCalendar.financialYearStart(date("2027-01-01"))).isEqualTo("2026-04-01");
        assertThat(AccountingCalendar.financialYearStart(date("2027-03-31"))).isEqualTo("2026-04-01");
        assertThat(AccountingCalendar.financialYearStart(date("2027-04-01"))).isEqualTo("2027-04-01");
        assertThat(AccountingCalendar.withinOneFinancialYear(date("2026-04-01"), date("2027-03-31"))).isTrue();
        assertThat(AccountingCalendar.withinOneFinancialYear(date("2027-03-31"), date("2027-04-01"))).isFalse();
    }

    @Test
    void todayIsTheDateInIndia() {
        assertThat(todayAt("2027-02-28T18:29:59Z")).isEqualTo("2027-02-28");
        assertThat(todayAt("2027-02-28T18:30:00Z")).isEqualTo("2027-03-01");
        assertThat(todayAt("2027-02-28T23:30:00Z")).isEqualTo("2027-03-01");
    }

    @Test
    void labelsNameWholeMonthsWholeYearsAndCustomRanges() {
        assertThat(AccountingCalendar.label(date("2026-04-01"), date("2026-04-30"))).isEqualTo("Apr 2026");
        assertThat(AccountingCalendar.label(date("2027-02-01"), date("2027-02-28"))).isEqualTo("Feb 2027");
        assertThat(AccountingCalendar.label(date("2028-02-01"), date("2028-02-29"))).isEqualTo("Feb 2028");
        assertThat(AccountingCalendar.label(date("2028-02-01"), date("2028-02-28")))
                .isEqualTo("1 Feb 2028 - 28 Feb 2028");
        assertThat(AccountingCalendar.label(date("2026-04-01"), date("2027-03-31"))).isEqualTo("FY 2026-27");
        assertThat(AccountingCalendar.label(date("2099-04-01"), date("2100-03-31"))).isEqualTo("FY 2099-00");
        assertThat(AccountingCalendar.label(date("2026-04-01"), date("2026-06-15")))
                .isEqualTo("1 Apr 2026 - 15 Jun 2026");
    }

    @Test
    void onlyOpenAcceptsOrdinaryEntriesAndClosingAcceptsAdjustments() {
        assertThat(PeriodStatus.OPEN.accepts(EntryKind.ORDINARY)).isTrue();
        assertThat(PeriodStatus.OPEN.accepts(EntryKind.ADJUSTMENT)).isTrue();
        assertThat(PeriodStatus.CLOSING.accepts(EntryKind.ORDINARY)).isFalse();
        assertThat(PeriodStatus.CLOSING.accepts(EntryKind.ADJUSTMENT)).isTrue();
        assertThat(PeriodStatus.CLOSED.accepts(EntryKind.ORDINARY)).isFalse();
        assertThat(PeriodStatus.CLOSED.accepts(EntryKind.ADJUSTMENT)).isFalse();
    }

    @Test
    void eachRequestKindTakesOnlyItsOwnFields() {
        LocalDate year = date("2026-04-01");
        new PeriodChange(PeriodRequestKind.MODE_CHANGE, AccountingPeriodMode.ANNUAL, null, null, null, null);
        new PeriodChange(PeriodRequestKind.MANUAL_CREATE, null, null, year, date("2026-06-30"), null);
        new PeriodChange(PeriodRequestKind.MANUAL_EDIT, null, 7L, null, date("2026-06-30"), null);
        new PeriodChange(PeriodRequestKind.REOPEN, null, 7L, null, null, null);
        new PeriodChange(PeriodRequestKind.FINANCIAL_YEAR_CLOSE, null, null, null, null, year);

        assertInvalid(PeriodRequestKind.MODE_CHANGE, null, null, null, null, null);
        assertInvalid(PeriodRequestKind.MODE_CHANGE, AccountingPeriodMode.ANNUAL, 7L, null, null, null);
        assertInvalid(PeriodRequestKind.MANUAL_CREATE, null, null, "2026-04-01", null, null);
        assertInvalid(PeriodRequestKind.MANUAL_CREATE, null, null, "2026-04-02", "2026-04-01", null);
        assertInvalid(PeriodRequestKind.MANUAL_CREATE, null, null, "2027-03-01", "2027-04-01", null);
        assertInvalid(PeriodRequestKind.MANUAL_EDIT, null, 7L, "2026-04-01", "2026-04-30", null);
        assertInvalid(PeriodRequestKind.REOPEN, null, null, null, null, null);
        assertInvalid(PeriodRequestKind.REOPEN, null, 7L, null, "2026-04-30", null);
        assertInvalid(PeriodRequestKind.FINANCIAL_YEAR_CLOSE, null, null, null, null, null);
        assertInvalid(PeriodRequestKind.FINANCIAL_YEAR_CLOSE, null, 7L, null, null, "2026-04-01");
    }

    private static void assertInvalid(
            PeriodRequestKind kind, AccountingPeriodMode mode, Long periodId, String startsOn, String endsOn,
            String financialYearStart) {
        assertThatThrownBy(() -> new PeriodChange(
                        kind, mode, periodId, nullableDate(startsOn), nullableDate(endsOn),
                        nullableDate(financialYearStart)))
                .isInstanceOf(AccountingPeriodRequestException.class);
    }

    private static LocalDate nullableDate(String value) {
        return value == null ? null : date(value);
    }

    private static LocalDate todayAt(String instant) {
        return AccountingCalendar.today(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    private static LocalDate date(String value) {
        return LocalDate.parse(value);
    }
}
