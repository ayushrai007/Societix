package com.societix.governance.api;

import com.societix.platform.identity.domain.Role;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.UUID;

/** Leave cover: {@code delegateMembershipId} holds the delegator's {@code role} from start to end, both included. */
public record DelegationRequest(
        @NotNull UUID delegatorMembershipId,
        @NotNull UUID delegateMembershipId,
        @NotNull Role role,
        @NotNull LocalDate startsOn,
        @NotNull LocalDate endsOn,
        @NotBlank @Size(max = 500) String reason) {}
