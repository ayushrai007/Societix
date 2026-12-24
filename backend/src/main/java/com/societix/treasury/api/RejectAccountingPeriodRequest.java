package com.societix.treasury.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RejectAccountingPeriodRequest(@NotBlank @Size(max = 500) String reason) {}
