package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A society's contract with a vendor. {@code vendorReference} is the same reference vendor payouts
 * carry (SOC-106), which links a contract to the payouts made under it.
 */
public record VendorContract(
        UUID id,
        UUID tenantId,
        String vendorReference,
        String vendorName,
        String scope,
        long contractValueMinor,
        LocalDate startsOn,
        LocalDate endsOn,
        RenewalType renewalType,
        Integer renewalNoticeDays,
        String documentReference,
        boolean terminated,
        LocalDate terminatedOn,
        UUID createdByMembershipId,
        Instant createdAt,
        PayoutLink payouts) {

    /** The payouts recorded against the contract's vendor reference while the contract runs. */
    public record PayoutLink(long executedNetMinor, int executedCount, int pendingCount) {}

    /** The last day the contract covers: its termination date, else its end date, else open. */
    public LocalDate coveredUntil() {
        return terminatedOn != null ? terminatedOn : endsOn;
    }
}
