package com.societix.platform.identity.api;

import java.time.LocalDate;
import java.util.UUID;

/** An active owner of a unit and their share in basis points (10000 = 100%) (SOC-17). */
public record UnitOwnerResponse(UUID membershipId, int shareBasisPoints, LocalDate startsOn) {}
