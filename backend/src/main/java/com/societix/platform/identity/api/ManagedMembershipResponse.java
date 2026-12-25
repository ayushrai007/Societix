package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import java.util.Set;
import java.util.UUID;

/**
 * @param displayName the member's name (SOC-16)
 * @param nameVerified whether a Secretary approved the request having seen the name
 * @param unitLabel the label of the unit the member currently occupies, or null
 */
public record ManagedMembershipResponse(
        UUID membershipId,
        MembershipType membershipType,
        MembershipStatus status,
        String displayName,
        boolean nameVerified,
        String unitLabel,
        String verifiedPhoneNumber,
        Set<Role> roles,
        long authorizationVersion) {}
