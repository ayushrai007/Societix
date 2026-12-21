package com.societix.platform.identity.api;

import java.time.LocalDate;
import java.util.UUID;

/**
 * An active owner of a unit and their share in basis points (10000 = 100%) (SOC-17). A {@code null}
 * share is unknown: old records could not say it, or a co-owner was approved and the Secretary has not
 * recorded the new shares yet.
 */
public record UnitOwnerResponse(UUID membershipId, Integer shareBasisPoints, LocalDate startsOn) {}
