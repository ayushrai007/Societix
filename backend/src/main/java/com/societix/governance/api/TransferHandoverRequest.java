package com.societix.governance.api;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/** The pack version the outgoing committee reviewed and hands over; it must be the latest. */
public record TransferHandoverRequest(@NotNull @Positive Integer packVersion) {}
