package com.societix.treasury.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * A proposed or approved bank account for a vendor. Only the last four digits are readable; the full
 * account number is held as ciphertext. {@code validTo} is null while the revision is current.
 */
public record VendorBankRevision(
        UUID id,
        UUID tenantId,
        UUID vendorId,
        String accountLast4,
        byte[] accountEncrypted,
        String ifsc,
        String beneficiaryName,
        BankRevisionStatus status,
        UUID proposedBy,
        Instant proposedAt,
        UUID approvedBy,
        Instant approvedAt,
        Instant validFrom,
        Instant validTo,
        String idempotencyKey,
        long version) {

    public boolean current() {
        return status == BankRevisionStatus.APPROVED && validTo == null;
    }
}
