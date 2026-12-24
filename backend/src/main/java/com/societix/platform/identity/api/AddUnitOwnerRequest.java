package com.societix.platform.identity.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Records that an approved member owns a unit (SOC-17). Co-owners' active shares may add up to at
 * most 10000 basis points. {@code startsOn} defaults to today.
 */
public record AddUnitOwnerRequest(
        @NotNull UUID membershipId,
        @NotNull @Min(1) @Max(10000) Integer shareBasisPoints,
        LocalDate startsOn) {}
