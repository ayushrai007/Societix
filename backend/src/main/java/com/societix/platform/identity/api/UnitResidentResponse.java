package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.ResidenceRelationship;
import java.time.LocalDate;
import java.util.UUID;

/** A member who currently lives in or looks after a unit (SOC-17). */
public record UnitResidentResponse(UUID membershipId, ResidenceRelationship relationship, LocalDate movedInOn) {}
