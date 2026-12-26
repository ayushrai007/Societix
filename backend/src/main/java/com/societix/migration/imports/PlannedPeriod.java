package com.societix.migration.imports;

import java.time.LocalDate;

/**
 * An earlier financial year's accounting period: before the commit, one it would create; after it, one
 * it created.
 *
 * @param mode the society's mode for the period's financial year: {@code MONTHLY}, {@code ANNUAL} or
 *     {@code MANUAL}
 * @param periodId the created period, or null before the commit
 */
public record PlannedPeriod(LocalDate startsOn, LocalDate endsOn, String mode, Long periodId) {}
