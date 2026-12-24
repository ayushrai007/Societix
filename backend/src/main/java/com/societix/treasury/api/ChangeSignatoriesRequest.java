package com.societix.treasury.api;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

/** The complete new signatory set for an account, effective from the given date. */
public record ChangeSignatoriesRequest(
        @NotEmpty @Size(max = 10) Set<@NotNull UUID> signatoryMembershipIds,
        @NotNull LocalDate effectiveFrom,
        @NotNull @jakarta.validation.constraints.PositiveOrZero Long expectedVersion) {}
