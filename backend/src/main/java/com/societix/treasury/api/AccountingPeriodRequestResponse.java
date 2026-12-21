package com.societix.treasury.api;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.domain.AccountingPeriodRequest;
import com.societix.treasury.domain.PeriodRequestKind;
import com.societix.treasury.domain.PeriodRequestStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record AccountingPeriodRequestResponse(
        UUID id,
        PeriodRequestKind kind,
        PeriodRequestStatus status,
        AccountingPeriodMode mode,
        LocalDate effectiveFrom,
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
        return new AccountingPeriodRequestResponse(
                request.id(),
                request.change().kind(),
                request.status(),
                request.change().mode(),
                request.effectiveFrom(),
                request.periodId(),
                request.change().startsOn(),
                request.change().endsOn(),
                request.reason(),
                request.makerId(),
                request.requestedAt(),
                request.checkerId(),
                request.decisionReason(),
                request.decidedAt());
    }
}
