package com.societix.treasury.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

/**
 * A society bank account to record. Only the last four digits of the account number are accepted, so
 * a full account number is never received, stored or logged.
 */
public record CreateBankAccountRequest(
        @NotBlank @Size(max = 100) String accountLabel,
        @NotBlank @Size(max = 100) String bankName,
        @NotNull @Pattern(regexp = "^[A-Z]{4}0[A-Z0-9]{6}$", message = "must be an 11-character IFSC") String ifsc,
        @NotNull @Pattern(regexp = "^[0-9]{4}$", message = "must be the last four digits") String accountNumberLast4,
        @NotEmpty @Size(max = 10) Set<@NotNull UUID> signatoryMembershipIds,
        @NotNull LocalDate signatoriesEffectiveFrom) {}
