package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A society's contract with a vendor in the vendor master (SOC-112). {@code vendorId} links the
 * contract to the payouts made to the same vendor; {@code vendorReference} (the vendor's display name)
 * and {@code vendorName} (its legal name) are copies kept as they were when the contract was recorded.
 */
public record VendorContract(
        UUID id,
        UUID tenantId,
        UUID vendorId,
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
        PayoutLink payouts,
        long version) {

    /** The payouts made to the contract's vendor while the contract runs. */
    public record PayoutLink(long executedNetMinor, int executedCount, int pendingCount) {}

    /** When the renewal reminder is due: the end date less the notice days, or none without both. */
    public LocalDate renewalReminderOn() {
        return endsOn == null || renewalNoticeDays == null ? null : endsOn.minusDays(renewalNoticeDays);
    }

    /** The last day the contract covers: its termination date, else its end date, else open. */
    public LocalDate coveredUntil() {
        return terminatedOn != null ? terminatedOn : endsOn;
    }
}
