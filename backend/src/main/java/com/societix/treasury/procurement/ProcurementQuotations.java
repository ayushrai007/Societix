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

    record RequestLineRow(
            int lineNo, String description, BigDecimal qty, String uom, long estRateMinor, long estAmountMinor,
            String hsnSac) {}

    /** One vendor's quotation. Amounts are paise; {@code status} is RECEIVED, SHORTLISTED, SELECTED or REJECTED. */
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
            boolean hasDocument,
            List<QuotationLineRow> lines) {

        public QuotationRow {
            lines = List.copyOf(lines);
        }
    }

    /** One quoted line; {@code requestLineNo} is the request line it prices, when the maker named one. */
    record QuotationLineRow(
            int lineNo,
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
