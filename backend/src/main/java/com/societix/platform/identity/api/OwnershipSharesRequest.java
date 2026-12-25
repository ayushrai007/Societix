package com.societix.platform.identity.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The Secretary's explicit allocation of a unit's ownership shares from {@code effectiveFrom} (SOC-17).
 * It names every current owner once; their shares add up to at most 10000 basis points.
 * {@code expectedVersion} is the {@code version} that {@code GET /units/{id}/owners} returned.
 */
public record OwnershipSharesRequest(
        @NotNull LocalDate effectiveFrom,
        @NotEmpty List<@Valid @NotNull Share> shares,
        @NotNull Long expectedVersion) {

    public record Share(@NotNull UUID membershipId, @NotNull @Min(1) @Max(10000) Integer shareBasisPoints) {}
}
