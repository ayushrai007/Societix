package com.societix.platform.identity.api;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record SelectSocietyRequest(@NotNull UUID societyId) {}
