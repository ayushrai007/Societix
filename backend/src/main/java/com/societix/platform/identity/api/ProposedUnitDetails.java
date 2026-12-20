package com.societix.platform.identity.api;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * A unit the applicant proposes. {@code blockId} names one of the society's blocks and is the only way a
 * proposed unit is placed in a block (SOC-18); {@code wing} is a free-text note and never decides that.
 */
public record ProposedUnitDetails(
        @NotBlank @Size(max = 80) String unitLabel,
        @Size(max = 80) String wing,
        @Size(max = 40) String floorLabel,
        @DecimalMin(value = "0.0", inclusive = false) @Digits(integer = 8, fraction = 2) BigDecimal carpetAreaSqft,
        UUID blockId) {

    public ProposedUnitDetails(String unitLabel, String wing, String floorLabel, BigDecimal carpetAreaSqft) {
        this(unitLabel, wing, floorLabel, carpetAreaSqft, null);
    }
}
