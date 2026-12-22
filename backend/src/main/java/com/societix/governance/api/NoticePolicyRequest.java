package com.societix.governance.api;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * The society's minimum notice period for general meetings, in clear days. {@code confirmed} must be
 * true: the Secretary confirms the value matches the society's state co-operative act and bylaws.
 */
public record NoticePolicyRequest(
        @NotNull @Min(1) @Max(365) Integer minimumNoticeDays,
        @NotNull @AssertTrue(message = "must be true: confirm the period matches the society's state act and bylaws")
                Boolean confirmed) {}
