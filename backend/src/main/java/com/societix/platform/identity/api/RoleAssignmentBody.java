package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.Role;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.Set;

public record RoleAssignmentBody(@NotEmpty Set<Role> roles, @NotNull @PositiveOrZero Long expectedVersion) {}
