package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.MembershipType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * @param displayName the name the Secretary sees when approving, at most 120 characters (SOC-16)
 * @param email optional; stored encrypted and never logged
 */
public record MembershipRequestBody(
        @NotNull UUID societyId,
        @NotNull MembershipType membershipType,
        @Valid UnitApplicationRequest unitApplication,
        @NotBlank @Size(max = 120) String displayName,
        @Email @Size(max = 254) String email) {}
