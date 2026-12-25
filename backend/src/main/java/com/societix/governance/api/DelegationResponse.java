package com.societix.governance.api;

import com.societix.governance.domain.CommitteeDelegation;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** One leave cover as the committee sees it, with its reason. {@code status} is as of today. */
public record DelegationResponse(
        UUID id,
        UUID termId,
        UUID delegatorMembershipId,
        UUID delegateMembershipId,
        String role,
        LocalDate startsOn,
        LocalDate endsOn,
        String reason,
        String status,
        UUID recordedByMembershipId,
        Instant createdAt,
        Instant revokedAt) {

    static DelegationResponse from(CommitteeDelegation delegation, LocalDate today) {
        return new DelegationResponse(
                delegation.id(),
                delegation.termId(),
                delegation.delegatorMembershipId(),
                delegation.delegateMembershipId(),
                delegation.role().name(),
                delegation.startsOn(),
                delegation.endsOn(),
                delegation.reason(),
                delegation.statusOn(today),
                delegation.recordedByMembershipId(),
                delegation.createdAt(),
                delegation.revokedAt());
    }
}
