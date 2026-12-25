package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.Role;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.Set;
import java.util.UUID;

/** Approval roles and an optional existing unit to link a proposed-unit application to. */
public record MembershipApprovalBody(
        @NotEmpty Set<Role> roles, UUID unitId, @NotNull @PositiveOrZero Long expectedVersion) {}
