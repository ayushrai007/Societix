package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.Role;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One resident in the directory (SOC-142). {@code phoneNumber} is present only when that resident chose to
 * show it to members; otherwise it is null. {@code displayName} is the name the member gave (SOC-16), and
 * {@code unitLabels} lists the units they live in or own today.
 */
public record DirectoryEntryResponse(UUID membershipId, String displayName, List<String> unitLabels, Set<Role> roles, String phoneNumber) {}
