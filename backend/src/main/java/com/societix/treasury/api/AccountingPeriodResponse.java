package com.societix.treasury.api;

import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriod;
import com.societix.treasury.domain.PeriodOrigin;
import com.societix.treasury.domain.PeriodStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record AccountingPeriodResponse(
        long id,
        String label,
        LocalDate startsOn,
        LocalDate endsOn,
        LocalDate financialYearStart,
        PeriodStatus status,
        PeriodOrigin origin,
        UUID closingStartedBy,
        Instant closingStartedAt,
        UUID closedBy,
        Instant closedAt) {

    static AccountingPeriodResponse from(AccountingPeriod period) {
        return new AccountingPeriodResponse(
                period.id(),
                AccountingCalendar.label(period.startsOn(), period.endsOn()),
                period.startsOn(),
                period.endsOn(),
                period.financialYearStart(),
                period.status(),
                period.origin(),
                period.closingStartedBy(),
                period.closingStartedAt(),
                period.closedBy(),
                period.closedAt());
    }
}
