package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.ResidenceRelationship;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * One stay in a unit. {@code movedInOn} and {@code movedOutOn} are society-local calendar dates;
 * {@code startedAt} and {@code endedAt} are when the stay was recorded (SOC-17).
 */
public record UnitOccupancyHistoryResponse(
        UUID membershipId,
        ResidenceRelationship relationship,
        LocalDate movedInOn,
        LocalDate movedOutOn,
        OffsetDateTime startedAt,
        OffsetDateTime endedAt) {}
