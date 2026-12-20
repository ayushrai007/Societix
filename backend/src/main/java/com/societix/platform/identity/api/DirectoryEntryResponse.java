package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.Role;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One resident in the directory (SOC-142). {@code phoneNumber} is present only when that resident chose to
 * show it to members; otherwise it is null.
 */
public record DirectoryEntryResponse(UUID membershipId, List<String> unitLabels, Set<Role> roles, String phoneNumber) {}
