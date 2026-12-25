package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.MeterKind;
import java.util.UUID;

public record UnitMeterResponse(UUID meterId, MeterKind meterKind, String meterNumber) {}
