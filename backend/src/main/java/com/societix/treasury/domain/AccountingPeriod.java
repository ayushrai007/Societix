package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record AccountingPeriod(
        long id,
        LocalDate startsOn,
        LocalDate endsOn,
        LocalDate financialYearStart,
        PeriodStatus status,
        PeriodOrigin origin,
        UUID closingStartedBy,
        Instant closingStartedAt,
        UUID closedBy,
        Instant closedAt) {

    /** Whether an approved request may move this period's dates. */
    public boolean isEditable() {
        return origin == PeriodOrigin.MANUAL && status == PeriodStatus.OPEN;
    }
}
