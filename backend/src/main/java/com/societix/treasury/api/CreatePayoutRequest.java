package com.societix.treasury.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * SOC-112: a payout names a vendor from the vendor master instead of a free-text reference. SOC-113:
 * {@code bills} pays approved vendor bills; then {@code baseAmountMinor} is their total and GST and TDS
 * are zero, because the bills booked them.
 */
public record CreatePayoutRequest(
        @NotNull UUID vendorId,
        @NotNull LocalDate payoutDate,
        @Positive long baseAmountMinor,
        @PositiveOrZero long gstInputTaxMinor,
        @PositiveOrZero long tdsWithheldMinor,
        @Valid @Size(max = 50) List<BillPayment> bills) {

    public record BillPayment(@NotNull UUID billId, @Positive long amountMinor) {}
}
