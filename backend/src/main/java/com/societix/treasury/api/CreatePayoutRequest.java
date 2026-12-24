package com.societix.treasury.api;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.time.LocalDate;
import java.util.UUID;

/** SOC-112: a payout names a vendor from the vendor master instead of a free-text reference. */
public record CreatePayoutRequest(
        @NotNull UUID vendorId,
        @NotNull LocalDate payoutDate,
        @Positive long baseAmountMinor,
        @PositiveOrZero long gstInputTaxMinor,
        @PositiveOrZero long tdsWithheldMinor) {}
