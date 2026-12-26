package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * A vendor's invoice as the society owes it (SOC-113). {@code payableMinor} is what the society pays
 * the vendor: the gross amount plus input GST, less the TDS the society withholds.
 */
public record VendorBill(
        UUID id,
        UUID tenantId,
        UUID vendorId,
        String vendorInvoiceNo,
        LocalDate billDate,
        LocalDate dueOn,
        UUID poId,
        long grossMinor,
        long gstInputMinor,
        String tdsSection,
        long tdsMinor,
        long payableMinor,
        long expenseAccountId,
        long payableAccountId,
        VendorBillStatus status,
        String description,
        UUID makerId,
        UUID checkerId,
        Instant approvedAt,
        UUID transactionId,
        UUID cancelledBy,
        Instant cancelledAt,
        String cancelReason,
        UUID reversalTransactionId,
        String idempotencyKey,
        Instant createdAt,
        long version) {

    public VendorBill {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(vendorId, "vendorId must not be null");
        Objects.requireNonNull(vendorInvoiceNo, "vendorInvoiceNo must not be null");
        Objects.requireNonNull(billDate, "billDate must not be null");
        Objects.requireNonNull(dueOn, "dueOn must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(makerId, "makerId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
    }

    /** The amounts a request must carry; {@code null} when they are valid. */
    public static String invalidAmounts(
            LocalDate billDate, LocalDate dueOn, long grossMinor, long gstInputMinor, String tdsSection, long tdsMinor) {
        if (dueOn.isBefore(billDate)) {
            return "dueOn must not be before billDate";
        }
        if (grossMinor <= 0 || gstInputMinor < 0 || tdsMinor < 0) {
            return "grossMinor must be positive; gstInputMinor and tdsMinor must not be negative";
        }
        if (tdsMinor > 0 && tdsSection == null) {
            return "tdsSection is required when TDS is withheld and the vendor has no default section";
        }
        try {
            if (Math.subtractExact(Math.addExact(grossMinor, gstInputMinor), tdsMinor) <= 0) {
                return "the amount payable to the vendor must be positive";
            }
        } catch (ArithmeticException exception) {
            return "the bill amounts are too large";
        }
        return null;
    }
}
