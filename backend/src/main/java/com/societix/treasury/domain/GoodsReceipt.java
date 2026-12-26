package com.societix.treasury.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Goods received against a purchase order (SOC-115 part 2). A receipt that takes an order line past
 * what remains waits in {@code PENDING_APPROVAL} with its own approval round; {@code excessMinor} is the
 * value, including GST, of the quantity beyond what remained.
 */
public record GoodsReceipt(
        UUID id,
        UUID tenantId,
        int number,
        UUID orderId,
        LocalDate receivedOn,
        String note,
        GoodsReceiptStatus status,
        long excessMinor,
        UUID approvalRoundId,
        UUID policyId,
        Integer policyVersion,
        String termsDigest,
        UUID decidedBy,
        Instant decidedAt,
        String decisionReason,
        UUID recordedBy,
        Instant createdAt,
        UUID reversedBy,
        Instant reversedAt,
        String reverseReason,
        long version,
        List<Line> lines) {

    public GoodsReceipt {
        lines = lines == null ? List.of() : List.copyOf(lines);
    }

    public GoodsReceipt withLines(List<Line> newLines) {
        return new GoodsReceipt(id, tenantId, number, orderId, receivedOn, note, status, excessMinor, approvalRoundId,
                policyId, policyVersion, termsDigest, decidedBy, decidedAt, decisionReason, recordedBy, createdAt,
                reversedBy, reversedAt, reverseReason, version, newLines);
    }

    /** One received line; {@code remainingBefore} is what remained on the order line when it was recorded. */
    public record Line(int lineNo, UUID orderLineId, BigDecimal qty, BigDecimal remainingBefore, BigDecimal excessQty) {}
}
