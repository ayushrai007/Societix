package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.domain.UnitType;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * A unit. {@code blockId} and {@code blockName} are null in a society without blocks. The attributes
 * from {@code unitType} on are what SOC-101 charge rules read (SOC-18).
 */
public record UnitResponse(
        UUID unitId,
        UUID blockId,
        String blockName,
        String unitLabel,
        String wing,
        String floorLabel,
        BigDecimal carpetAreaSqft,
        UnitLifecycleState lifecycleState,
        long version,
        UnitType unitType,
        BigDecimal superBuiltupAreaSqft,
        Integer bedrooms,
        String intercomExtension,
        String billingAddress) {}
