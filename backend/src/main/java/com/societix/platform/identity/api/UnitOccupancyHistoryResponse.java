package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.UnitRelationship;
import java.time.OffsetDateTime;
import java.util.UUID;

public record UnitOccupancyHistoryResponse(
        UUID membershipId,
        UnitRelationship relationship,
        OffsetDateTime startedAt,
        OffsetDateTime endedAt) {}
