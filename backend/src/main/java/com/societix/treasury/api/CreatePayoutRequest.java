package com.societix.treasury.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

public record CreatePayoutRequest(
        @NotBlank @Size(max = 120) String vendorReference,
        @NotNull LocalDate payoutDate,
        @Positive long baseAmountMinor,
        @PositiveOrZero long gstInputTaxMinor,
        @PositiveOrZero long tdsWithheldMinor) {}
