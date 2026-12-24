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

    /** A close starts, or an approved reopen puts a closed period back one step. */
    public AccountingPeriod closing(UUID startedBy, Instant startedAt) {
        return with(PeriodStatus.CLOSING, startedBy, startedAt, null, null);
    }

    public AccountingPeriod closed(UUID confirmedBy, Instant confirmedAt) {
        return with(PeriodStatus.CLOSED, closingStartedBy, closingStartedAt, confirmedBy, confirmedAt);
    }

    public AccountingPeriod opened() {
        return with(PeriodStatus.OPEN, null, null, null, null);
    }

    private AccountingPeriod with(
            PeriodStatus newStatus, UUID startedBy, Instant startedAt, UUID confirmedBy, Instant confirmedAt) {
        return new AccountingPeriod(
                id, startsOn, endsOn, financialYearStart, newStatus, origin,
                startedBy, startedAt, confirmedBy, confirmedAt);
    }
}
