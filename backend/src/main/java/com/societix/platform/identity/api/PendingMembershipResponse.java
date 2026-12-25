package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.MembershipType;
import java.time.Instant;
import java.util.UUID;

/**
 * @param displayName the name the applicant gave (SOC-16)
 * @param unitLabel the label of the unit applied for, existing or proposed; null for a guard
 */
public record PendingMembershipResponse(
        UUID membershipId,
        MembershipType membershipType,
        String displayName,
        String unitLabel,
        String verifiedPhoneNumber,
        Instant requestedAt,
        UnitApplicationDetailsResponse unitApplication,
        long authorizationVersion) {}
