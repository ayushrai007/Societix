package com.societix.governance.domain;

import com.societix.platform.identity.domain.Role;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Leave cover (SOC-169): the delegate holds the delegator's seat role from {@code startsOn} to
 * {@code endsOn}, both days included, unless revoked first. {@code appliedAt} is when the role was
 * given and {@code roleAdded} whether the delegation was what gave it; {@code liftedAt} is when the
 * cover ended.
 */
public record CommitteeDelegation(
        UUID id,
        UUID termId,
        UUID delegatorMembershipId,
        UUID delegateMembershipId,
        Role role,
        LocalDate startsOn,
        LocalDate endsOn,
        String reason,
        UUID recordedByMembershipId,
        Instant createdAt,
        Instant appliedAt,
        Boolean roleAdded,
        Instant liftedAt,
        Instant revokedAt,
        UUID revokedByMembershipId) {

    public boolean coversOn(LocalDate day) {
        return revokedAt == null && !day.isBefore(startsOn) && !day.isAfter(endsOn);
    }

    /** SCHEDULED, ACTIVE, ENDED or REVOKED, as of {@code today}. */
    public String statusOn(LocalDate today) {
        if (revokedAt != null) {
            return "REVOKED";
        }
        if (today.isBefore(startsOn)) {
            return "SCHEDULED";
        }
        return today.isAfter(endsOn) ? "ENDED" : "ACTIVE";
    }
}
