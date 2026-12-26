package com.societix.treasury.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A vendor's quotation for a purchase request (SOC-115), with structured lines that compare across
 * vendors: the request line each prices, HSN/SAC, quantity, rate, discount and GST.
 * {@code needsReconfirmation} is set when a request line it prices was removed or changed after it was
 * recorded; until it is reconfirmed it does not count towards the minimum and cannot be selected.
 */
public record Quotation(
        UUID id,
        UUID tenantId,
        UUID requestId,
        UUID vendorId,
        String vendorName,
        String vendorQuoteRef,
        LocalDate quoteDate,
        LocalDate validUntil,
        String paymentTerms,
        String deliveryTerms,
        UUID documentId,
        long amountMinor,
        long gstMinor,
        long totalMinor,
        QuotationStatus status,
        boolean needsReconfirmation,
        UUID recordedBy,
        Instant createdAt,
        long version,
        List<Line> lines) {

    public Quotation {
        lines = lines == null ? List.of() : List.copyOf(lines);
    }

    public Quotation withLines(List<Line> newLines) {
        return new Quotation(id, tenantId, requestId, vendorId, vendorName, vendorQuoteRef, quoteDate, validUntil,
                paymentTerms, deliveryTerms, documentId, amountMinor, gstMinor, totalMinor, status,
                needsReconfirmation, recordedBy, createdAt, version, newLines);
    }

    /**
     * One line. {@code requestLineId} is the stable id of the request line it prices, when named;
     * {@code requestLineNo} is that line's current position, empty if the line was removed.
     * {@code taxableMinor} is {@code round(qty x rateMinor) - discountMinor}.
     */
    public record Line(
            int lineNo,
            UUID requestLineId,
            Integer requestLineNo,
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
            long lineTotalMinor) {

        public long gstMinor() {
            return cgstMinor + sgstMinor + igstMinor;
        }
    }
}
