package com.societix.platform.identity.domain;

import java.math.BigDecimal;
import java.util.UUID;

public record UnitApplicationDetails(
        UUID unitId,
        String unitLabel,
        String wing,
        String floorLabel,
        BigDecimal carpetAreaSqft,
        UnitLifecycleState lifecycleState,
        UnitRelationship relationship,
        UUID blockId) {}
