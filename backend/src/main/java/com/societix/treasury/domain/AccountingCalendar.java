package com.societix.treasury.domain;

import java.time.Clock;
import java.time.LocalDate;
import java.time.Month;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The Indian accounting calendar: a financial year runs from 1 April to 31 March, and "today" is
 * always the date in India, whatever time zone the server or the job scheduler uses.
 */
public final class AccountingCalendar {

    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMM uuuu", Locale.ENGLISH);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH);

    private AccountingCalendar() {}

    public static LocalDate today(Clock clock) {
        return LocalDate.ofInstant(clock.instant(), INDIA);
    }

    /** The 1 April that starts the financial year containing {@code date}. */
    public static LocalDate financialYearStart(LocalDate date) {
        int year = date.getMonthValue() < Month.APRIL.getValue() ? date.getYear() - 1 : date.getYear();
        return LocalDate.of(year, Month.APRIL, 1);
    }

    public static boolean withinOneFinancialYear(LocalDate startsOn, LocalDate endsOn) {
        return financialYearStart(startsOn).equals(financialYearStart(endsOn));
    }

    /** For example {@code Apr 2026}, {@code FY 2026-27}, or {@code 1 Apr 2026 - 15 Jun 2026}. */
    public static String label(LocalDate startsOn, LocalDate endsOn) {
        if (startsOn.getDayOfMonth() == 1 && endsOn.equals(YearMonth.from(startsOn).atEndOfMonth())) {
            return MONTH.format(startsOn);
        }
        if (startsOn.equals(financialYearStart(startsOn)) && endsOn.equals(startsOn.plusYears(1).minusDays(1))) {
            return "FY %d-%02d".formatted(startsOn.getYear(), endsOn.getYear() % 100);
        }
        return DAY.format(startsOn) + " - " + DAY.format(endsOn);
    }
}
