package com.societix.treasury.api;

import com.societix.treasury.domain.VendorContract;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** A vendor contract with the payouts recorded against it. Amounts are in minor units (paise). */
public record VendorContractResponse(
        UUID id,
        UUID vendorId,
        String vendorReference,
        String vendorName,
        String scope,
        long contractValueMinor,
        LocalDate startsOn,
        LocalDate endsOn,
        String renewalType,
        Integer renewalNoticeDays,
        LocalDate renewalReminderOn,
        String documentReference,
        String status,
        LocalDate terminatedOn,
        UUID createdByMembershipId,
        Instant createdAt,
        long executedPayoutsNetMinor,
        int executedPayoutCount,
        int pendingPayoutCount,
        long version) {

    static VendorContractResponse from(VendorContract contract) {
        return new VendorContractResponse(
                contract.id(),
                contract.vendorId(),
                contract.vendorReference(),
                contract.vendorName(),
                contract.scope(),
                contract.contractValueMinor(),
                contract.startsOn(),
                contract.endsOn(),
                contract.renewalType().name(),
                contract.renewalNoticeDays(),
                contract.renewalReminderOn(),
                contract.documentReference(),
                contract.terminated() ? "TERMINATED" : "ACTIVE",
                contract.terminatedOn(),
                contract.createdByMembershipId(),
                contract.createdAt(),
                contract.payouts().executedNetMinor(),
                contract.payouts().executedCount(),
                contract.payouts().pendingCount(),
                contract.version());
    }
}
