package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.MeterKind;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record UnitMeterRequest(@NotNull MeterKind meterKind, @NotBlank @Size(max = 40) String meterNumber) {}
