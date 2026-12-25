package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** One of the caller's memberships, in any society (SOC-15). {@code selected} marks the society their token speaks for. */
public record MyMembershipResponse(
        UUID societyId,
        String societyName,
        UUID membershipId,
        MembershipType membershipType,
        MembershipStatus status,
        Set<Role> roles,
        List<String> unitLabels,
        boolean selected) {}
