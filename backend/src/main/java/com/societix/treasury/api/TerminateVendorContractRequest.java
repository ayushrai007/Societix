package com.societix.treasury.api;

import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;

public record TerminateVendorContractRequest(@NotNull LocalDate terminatedOn) {}
