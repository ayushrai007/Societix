package com.societix.treasury.posting;

import java.time.LocalDate;

/** A date range for an accounting period, both ends included. */
public record PeriodRange(LocalDate startsOn, LocalDate endsOn) {}
