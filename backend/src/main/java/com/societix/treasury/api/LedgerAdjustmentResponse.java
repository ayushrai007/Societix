package com.societix.treasury.api;

import com.societix.treasury.domain.JournalLine;
import com.societix.treasury.domain.LedgerAdjustment;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record LedgerAdjustmentResponse(
        UUID id, LocalDate date, long periodId, String reason, UUID postedBy, Instant postedAt, List<Line> lines) {

    public record Line(String accountCode, long debitMinor, long creditMinor, String memo) {

        private static Line from(JournalLine line) {
            return new Line(line.accountCode(), line.debitMinor(), line.creditMinor(), line.memo());
        }
    }

    static LedgerAdjustmentResponse from(LedgerAdjustment adjustment) {
        return new LedgerAdjustmentResponse(
                adjustment.id(),
                adjustment.date(),
                adjustment.periodId(),
                adjustment.reason(),
                adjustment.postedBy(),
                adjustment.postedAt(),
                adjustment.lines().stream().map(Line::from).toList());
    }
}
