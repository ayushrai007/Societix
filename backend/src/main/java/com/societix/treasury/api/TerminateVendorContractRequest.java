package com.societix.treasury.api;

import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;

/** {@code expectedVersion} is the contract version the caller read (SOC-50). */
public record TerminateVendorContractRequest(
        @NotNull LocalDate terminatedOn, @NotNull @jakarta.validation.constraints.PositiveOrZero Long expectedVersion) {}
