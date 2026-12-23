package com.societix.platform.identity.api;

import java.time.LocalDate;
import java.util.UUID;

/**
 * An ownership of a unit that has not ended, with its share in basis points (10000 = 100%) (SOC-17).
 * It is in effect on [{@code startsOn}, {@code endsOn}); {@code endsOn} is {@code null} when no end is
 * scheduled, and a scheduled change shows both the ownership ending and the one that follows it. A
 * {@code null} share is unknown: old records could not say it, or a co-owner was approved and the
 * Secretary has not recorded the new shares yet. {@code origin} is {@code RECORDED} for ownership the
 * Secretary or an approval recorded, and {@code LEGACY_RESIDENCE} for ownership inferred from an
 * owner's stay before SOC-17, whose dates are the stay's. {@code verified} is {@code true} for recorded
 * ownership and for inferred ownership the Secretary has confirmed; unverified ownership gives no vote.
 */
public record UnitOwnerResponse(
        UUID membershipId,
        Integer shareBasisPoints,
        LocalDate startsOn,
        LocalDate endsOn,
        String origin,
        boolean verified) {}
