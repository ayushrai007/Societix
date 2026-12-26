package com.societix.treasury.posting;

import java.time.LocalDate;
import java.util.List;

/**
 * The accounting periods a history import would add before the society's earliest period (SOC-200,
 * decided 2026-12-26): from 1 April of the financial year that holds the import's first date to the day
 * before the earliest period, each inside one financial year, in the society's own mode for that year.
 * This is the one exception to the rule that a new period follows the latest one (R8.2).
 *
 * @param periods the periods in date order; empty when none is needed or {@code problem} is set
 * @param problem why the periods cannot be added, or null
 */
public record EarlierPeriods(List<Planned> periods, String problem) {

    public EarlierPeriods {
        periods = List.copyOf(periods);
    }

    /**
     * One period to add.
     *
     * @param mode the society's mode for its financial year: {@code MONTHLY}, {@code ANNUAL} or {@code MANUAL}
     */
    public record Planned(LocalDate startsOn, LocalDate endsOn, String mode) {}

    /** One period an import created, with the mode of its financial year. */
    public record Created(long periodId, LocalDate startsOn, LocalDate endsOn, String mode) {}
}
