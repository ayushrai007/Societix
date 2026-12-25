package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.domain.UnitRelationship;
import java.math.BigDecimal;
import java.util.UUID;

public record UnitApplicationDetailsResponse(
        UUID unitId,
        String unitLabel,
        String wing,
        String floorLabel,
        BigDecimal carpetAreaSqft,
        UnitLifecycleState lifecycleState,
        UnitRelationship relationship,
        boolean proposed,
        UUID blockId) {}
