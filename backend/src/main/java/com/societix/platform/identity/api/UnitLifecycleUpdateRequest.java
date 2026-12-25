package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.UnitLifecycleState;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

public record UnitLifecycleUpdateRequest(
        @NotNull UnitLifecycleState lifecycleState, @NotNull @PositiveOrZero Long expectedVersion) {}
