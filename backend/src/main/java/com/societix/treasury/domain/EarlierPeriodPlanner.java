package com.societix.treasury.domain;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.posting.EarlierPeriods;
import com.societix.treasury.posting.EarlierPeriods.Planned;
import com.societix.treasury.posting.PeriodRange;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Plans the periods a history import adds before a society's earliest period (SOC-200, decided
 * 2026-12-26). Pure date arithmetic: no database and no clock.
 *
 * <p>The periods run from 1 April of the financial year that holds the first date to the day before the
 * earliest period. Each financial year uses the society's mode for it: {@code MONTHLY} and {@code ANNUAL}
 * years are generated as onboarding generates them, and {@code MANUAL} years take the listed ranges, which
 * must cover the year without a gap or an overlap. A generated year whose periods would not end exactly
 * on the day before the earliest period cannot join up, and is a problem rather than a shortened period.
 */
public final class EarlierPeriodPlanner {

    /** A guard against a mistyped year in a file: no history reaches back further than this. */
    public static final int MAX_YEARS = 50;

    private EarlierPeriodPlanner() {}

    /**
     * @param firstDate the import's first date, or null when it has none
     * @param earliestStart the start of the society's earliest period, or null when it has none
     * @param modeOfYear the society's mode for the financial year that starts on the given 1 April
     * @param manual the listed ranges for manual years, in date order
     */
    public static EarlierPeriods plan(
            LocalDate firstDate,
            LocalDate earliestStart,
            Function<LocalDate, AccountingPeriodMode> modeOfYear,
            List<PeriodRange> manual) {
        if (firstDate == null || (earliestStart != null && !firstDate.isBefore(earliestStart))) {
            return manual.isEmpty() ? none() : problem(
                    "Manual periods were listed with the import, but it needs no earlier accounting period");
        }
        if (earliestStart == null) {
            return problem("The society has no accounting period yet, so the import cannot tell which earlier "
                    + "periods to add; create the society's first period before importing its history");
        }
        LocalDate from = AccountingCalendar.financialYearStart(firstDate);
        LocalDate to = earliestStart.minusDays(1);
        if (from.plusYears(MAX_YEARS).isBefore(to)) {
            return problem("The import's first date, " + firstDate + ", is more than " + MAX_YEARS
                    + " financial years before the society's earliest period");
        }
        List<Planned> planned = new ArrayList<>();
        int next = 0;
        for (LocalDate year = from; !year.isAfter(to); year = year.plusYears(1)) {
            LocalDate yearEnd = min(year.plusYears(1).minusDays(1), to);
            AccountingPeriodMode mode = modeOfYear.apply(year);
            if (mode == AccountingPeriodMode.MANUAL) {
                LocalDate expected = year;
                while (next < manual.size() && !manual.get(next).startsOn().isAfter(yearEnd)) {
                    PeriodRange range = manual.get(next);
                    if (!range.startsOn().equals(expected)) {
                        return problem("The manual period from " + range.startsOn() + " must start on " + expected
                                + ", so that the periods leave no gap or overlap");
                    }
                    if (range.endsOn().isAfter(yearEnd)) {
                        return problem("The manual period from " + range.startsOn() + " must end by " + yearEnd
                                + (yearEnd.equals(to) ? ", the day before the society's earliest period"
                                        : ", the end of its financial year"));
                    }
                    planned.add(new Planned(range.startsOn(), range.endsOn(), mode.name()));
                    expected = range.endsOn().plusDays(1);
                    next++;
                }
                if (!expected.isAfter(yearEnd)) {
                    return problem("The society keeps MANUAL periods in the financial year from " + year
                            + "; list manual periods with the import that cover " + expected + " to " + yearEnd);
                }
            } else {
                if (next < manual.size() && !manual.get(next).startsOn().isAfter(yearEnd)) {
                    return problem("The society uses " + mode + " periods in the financial year from " + year
                            + ", so manual periods cannot be listed for it");
                }
                int months = mode == AccountingPeriodMode.MONTHLY ? 1 : 12;
                for (LocalDate start = year; !start.isAfter(yearEnd); start = start.plusMonths(months)) {
                    LocalDate end = start.plusMonths(months).minusDays(1);
                    if (end.isAfter(yearEnd)) {
                        return problem("The society's earliest period starts on " + earliestStart + ", which is not "
                                + "where a " + mode + " period starts, so earlier " + mode
                                + " periods cannot join up with it");
                    }
                    planned.add(new Planned(start, end, mode.name()));
                }
            }
        }
        if (next < manual.size()) {
            return problem("The manual period from " + manual.get(next).startsOn() + " is outside the earlier "
                    + "financial years the import adds, " + from + " to " + to);
        }
        return new EarlierPeriods(planned, null);
    }

    private static LocalDate min(LocalDate first, LocalDate second) {
        return first.isBefore(second) ? first : second;
    }

    private static EarlierPeriods none() {
        return new EarlierPeriods(List.of(), null);
    }

    private static EarlierPeriods problem(String problem) {
        return new EarlierPeriods(List.of(), problem);
    }
}
