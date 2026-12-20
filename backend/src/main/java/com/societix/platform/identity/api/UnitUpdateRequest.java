package com.societix.platform.identity.api;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

public record UnitUpdateRequest(
        @NotBlank @Size(max = 80) String unitLabel,
        @Size(max = 80) String wing,
        @Size(max = 40) String floorLabel,
        @DecimalMin(value = "0.01") @Digits(integer = 8, fraction = 2) BigDecimal carpetAreaSqft,
        @NotNull @PositiveOrZero Long expectedVersion) {}
