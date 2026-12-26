package com.societix.treasury.procurement;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The quotations of one purchase request as structured rows, never free text (SOC-115, for SOC-183). */
public interface ProcurementQuotations {

    /** The request with its lines and every quotation with its lines, oldest quotation first; empty if unknown. */
    Optional<RequestQuotations> quotationsFor(UUID societyId, UUID requestId);

    record RequestQuotations(
            UUID requestId,
            int number,
            String title,
            String kind,
            String status,
            int revision,
            List<RequestLineRow> lines,
            List<QuotationRow> quotations) {

        public RequestQuotations {
            lines = List.copyOf(lines);
            quotations = List.copyOf(quotations);
        }
    }

    /** One current request line; {@code lineId} stays the same through every edit of the draft. */
    record RequestLineRow(
            UUID lineId,
            int lineNo, String description, BigDecimal qty, String uom, long estRateMinor, long estAmountMinor,
            String hsnSac) {}

    /**
     * One vendor's quotation. Amounts are paise; {@code status} is RECEIVED, SHORTLISTED, SELECTED or
     * REJECTED. {@code needsReconfirmation} means a request line it prices was removed or changed since
     * it was recorded, so its prices may not stand for the current request.
     */
    record QuotationRow(
            UUID quotationId,
            UUID vendorId,
            String vendorName,
            String vendorQuoteRef,
            LocalDate quoteDate,
            LocalDate validUntil,
            String paymentTerms,
            String deliveryTerms,
            long amountMinor,
            long gstMinor,
            long totalMinor,
            String status,
            boolean needsReconfirmation,
            boolean hasDocument,
            List<QuotationLineRow> lines) {

        public QuotationRow {
            lines = List.copyOf(lines);
        }
    }

    /**
     * One quoted line. {@code requestLineId} is the request line it prices, when the maker named one, and
     * {@code requestLineNo} that line's current position (empty once the line is removed).
     */
    record QuotationLineRow(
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
            long lineTotalMinor) {}
}
