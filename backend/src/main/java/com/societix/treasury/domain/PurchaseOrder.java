package com.societix.treasury.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A purchase order with its current lines (SOC-115 part 2). {@code requestId}, {@code requestRevisionId}
 * and {@code quotationId} are set for an order made from an approved purchase request. {@code revision}
 * counts submissions; {@code issuedRevision} is the last one that was approved.
 */
public record PurchaseOrder(
        UUID id,
        UUID tenantId,
        int number,
        UUID vendorId,
        String vendorName,
        UUID requestId,
        UUID requestRevisionId,
        UUID quotationId,
        LocalDate orderDate,
        LocalDate expectedDelivery,
        String deliveryTerms,
        String paymentTerms,
        long amountMinor,
        long gstMinor,
        long totalMinor,
        PurchaseOrderStatus status,
        int revision,
        Integer issuedRevision,
        UUID createdBy,
        Instant createdAt,
        UUID cancelledBy,
        Instant cancelledAt,
        String cancelReason,
        UUID closedBy,
        Instant closedAt,
        String closeReason,
        long version,
        List<Line> lines) {

    public PurchaseOrder {
        lines = lines == null ? List.of() : List.copyOf(lines);
    }

    public PurchaseOrder withLines(List<Line> newLines) {
        return new PurchaseOrder(id, tenantId, number, vendorId, vendorName, requestId, requestRevisionId, quotationId,
                orderDate, expectedDelivery, deliveryTerms, paymentTerms, amountMinor, gstMinor, totalMinor, status,
                revision, issuedRevision, createdBy, createdAt, cancelledBy, cancelledAt, cancelReason, closedBy,
                closedAt, closeReason, version, newLines);
    }

    /**
     * One current line. {@code id} stays the same through every edit and amendment, so receipts name a
     * line by it. {@code receivedQty} is the quantity in recorded receipts; {@code remainingQty} is the
     * ordered quantity less that, and is negative after an approved over-receipt.
     */
    public record Line(
            UUID id,
            int lineNo,
            UUID requestLineId,
            String description,
            String hsnSac,
            BigDecimal qty,
            String uom,
            long rateMinor,
            long discountMinor,
            long taxableMinor,
            long cgstMinor,
            long sgstMinor,
            long igstMinor,
            long lineTotalMinor,
            BigDecimal receivedQty) {

        public BigDecimal remainingQty() {
            return qty.subtract(receivedQty);
        }

        public long gstMinor() {
            return cgstMinor + sgstMinor + igstMinor;
        }
    }
}
