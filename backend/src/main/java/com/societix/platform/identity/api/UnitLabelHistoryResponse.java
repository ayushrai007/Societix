package com.societix.platform.identity.api;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A (block, label) pair the unit had until {@code validUntil} (SOC-18). */
public record UnitLabelHistoryResponse(UUID blockId, String unitLabel, OffsetDateTime validUntil) {}
