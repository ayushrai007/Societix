package com.societix.governance.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/** The society's minimum notice period for general meetings, in clear days. */
public record NoticePolicyRequest(@NotNull @Min(1) @Max(365) Integer minimumNoticeDays) {}
