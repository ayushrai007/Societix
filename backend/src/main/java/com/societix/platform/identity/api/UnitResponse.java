package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.UnitLifecycleState;
import java.math.BigDecimal;
import java.util.UUID;

public record UnitResponse(
        UUID unitId,
        String unitLabel,
        String wing,
        String floorLabel,
        BigDecimal carpetAreaSqft,
        UnitLifecycleState lifecycleState,
        long version) {}
