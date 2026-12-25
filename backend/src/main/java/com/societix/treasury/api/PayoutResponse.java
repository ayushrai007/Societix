package com.societix.treasury.api;

import com.societix.treasury.domain.PayoutStatus;
import com.societix.treasury.domain.VendorPayout;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record PayoutResponse(
        UUID id,
        UUID vendorId,
        String vendorReference,
        LocalDate payoutDate,
        long baseAmountMinor,
        long gstInputTaxMinor,
        long tdsWithheldMinor,
        long netAmountMinor,
        PayoutStatus status,
        UUID makerId,
        UUID checkerId,
        UUID vendorBankRevisionId,
        UUID ledgerTransactionId,
        Instant requestedAt,
        Instant approvedAt,
        Instant submittedAt,
        String providerReference,
        Instant executedAt,
        long version) {

    static PayoutResponse from(VendorPayout payout) {
        return new PayoutResponse(
                payout.id(),
                payout.vendorId(),
                payout.vendorReference(),
                payout.payoutDate(),
                payout.baseAmountMinor(),
                payout.gstInputTaxMinor(),
                payout.tdsWithheldMinor(),
                payout.netAmountMinor(),
                payout.status(),
                payout.makerId(),
                payout.checkerId(),
                payout.vendorBankRevisionId(),
                payout.ledgerTransactionId(),
                payout.requestedAt(),
                payout.approvedAt(),
                payout.submittedAt(),
                payout.providerReference(),
                payout.executedAt(),
                payout.version());
    }
}
