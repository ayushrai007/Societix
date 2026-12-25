package com.societix.treasury.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One vendor in a society's vendor master (SOC-112, DNC-14). The PAN is held only as ciphertext;
 * {@code panOnFile} says whether one is stored.
 */
public record Vendor(
        UUID id,
        UUID tenantId,
        String legalName,
        String displayName,
        String gstin,
        byte[] panEncrypted,
        String tdsSectionDefault,
        String msmeUdyam,
        String category,
        VendorStatus status,
        Long payableAccountId,
        long version,
        UUID createdBy,
        String idempotencyKey,
        Instant createdAt,
        Instant updatedAt) {

    public boolean panOnFile() {
        return panEncrypted != null;
    }

    public boolean active() {
        return status == VendorStatus.ACTIVE;
    }
}
