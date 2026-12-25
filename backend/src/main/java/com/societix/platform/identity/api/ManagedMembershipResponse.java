package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One member in the Secretary's list. The phone is masked (SOC-142); the full number needs
 * {@code POST /api/v1/memberships/{id}/phone-reveal}, which is recorded in the access log.
 *
 * @param displayName the member's name (SOC-16)
 * @param nameVerified whether a Secretary approved the request having seen the name
 * @param unitLabels the units the member lives in or looks after now, and the units they own today
 */
public record ManagedMembershipResponse(
        UUID membershipId,
        MembershipType membershipType,
        MembershipStatus status,
        String displayName,
        boolean nameVerified,
        String phoneMasked,
        Set<Role> roles,
        long authorizationVersion,
        List<String> unitLabels) {}
