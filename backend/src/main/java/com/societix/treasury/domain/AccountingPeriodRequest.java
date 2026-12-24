package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A maker-checker request to change a society's accounting periods.
 *
 * @param periodId the edited or reopened period, or the period that approving a creation produced
 * @param financialYearStart for a mode change, the first financial year the new mode applies to; for a
 *     financial-year close, the year to close
 */
public record AccountingPeriodRequest(
        UUID id,
        PeriodChange change,
        Long periodId,
        LocalDate financialYearStart,
        String reason,
        PeriodRequestStatus status,
        UUID makerId,
        Instant requestedAt,
        UUID checkerId,
        String decisionReason,
        String decisionIdempotencyKey,
        Instant decidedAt) {}
