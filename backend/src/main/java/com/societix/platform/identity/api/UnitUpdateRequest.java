package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.UnitType;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * Replaces a unit's details (PUT). Fields left out are cleared. A changed label or block keeps the
 * earlier pair in the unit's label history (SOC-18).
 */
public record UnitUpdateRequest(
        @NotBlank @Size(max = 80) String unitLabel,
        @Size(max = 80) String wing,
        @Size(max = 40) String floorLabel,
        @DecimalMin(value = "0.01") @Digits(integer = 8, fraction = 2) BigDecimal carpetAreaSqft,
        @NotNull @PositiveOrZero Long expectedVersion,
        UUID blockId,
        UnitType unitType,
        @DecimalMin(value = "0.01") @Digits(integer = 8, fraction = 2) BigDecimal superBuiltupAreaSqft,
        @Min(0) @Max(20) Integer bedrooms,
        @Pattern(regexp = "[0-9A-Za-z-]{1,16}") String intercomExtension,
        @Size(max = 500) String billingAddress) {}
