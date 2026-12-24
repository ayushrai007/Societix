package com.societix.treasury.api;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.domain.AccountingPeriodRequest;
import com.societix.treasury.domain.PeriodChange;
import com.societix.treasury.domain.PeriodRequestKind;
import com.societix.treasury.domain.PeriodRequestStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** {@code effectiveFrom} is set for a mode change, {@code financialYearStart} for a financial-year close. */
public record AccountingPeriodRequestResponse(
        UUID id,
        PeriodRequestKind kind,
        PeriodRequestStatus status,
        AccountingPeriodMode mode,
        LocalDate effectiveFrom,
        LocalDate financialYearStart,
        Long periodId,
        LocalDate startsOn,
        LocalDate endsOn,
        String reason,
        UUID makerId,
        Instant requestedAt,
        UUID checkerId,
        String decisionReason,
        Instant decidedAt) {

    static AccountingPeriodRequestResponse from(AccountingPeriodRequest request) {
        PeriodChange change = request.change();
        return new AccountingPeriodRequestResponse(
                request.id(),
                change.kind(),
                request.status(),
                change.mode(),
                change.mode() == null ? null : request.financialYearStart(),
                change.financialYearStart(),
                request.periodId(),
                change.startsOn(),
                change.endsOn(),
                request.reason(),
                request.makerId(),
                request.requestedAt(),
                request.checkerId(),
                request.decisionReason(),
                request.decidedAt());
    }
}
