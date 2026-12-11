package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.UnitLifecycleState;
import jakarta.validation.constraints.NotNull;

public record UnitLifecycleUpdateRequest(@NotNull UnitLifecycleState lifecycleState) {}
