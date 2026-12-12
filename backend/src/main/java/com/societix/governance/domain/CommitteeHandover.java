package com.societix.governance.domain;

import com.societix.platform.identity.domain.Role;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A change from the outgoing to the incoming committee, with its records of what changed. */
public record CommitteeHandover(
        UUID id,
        UUID outgoingTermId,
        UUID incomingTermId,
        HandoverStatus status,
        UUID createdByMembershipId,
        Instant createdAt,
        UUID transferredByMembershipId,
        Instant transferredAt,
        Integer transferredPackVersion,
        UUID cancelledByMembershipId,
        Instant cancelledAt,
        List<SignatoryPlan> signatoryPlan,
        List<AccessChange> accessChanges,
        List<Acknowledgement> acknowledgements) {

    public CommitteeHandover {
        signatoryPlan = List.copyOf(signatoryPlan);
        accessChanges = List.copyOf(accessChanges);
        acknowledgements = List.copyOf(acknowledgements);
    }

    /** The signatories a bank account will have once the handover transfers. */
    public record SignatoryPlan(UUID bankAccountId, Set<UUID> signatoryMembershipIds) {

        public SignatoryPlan {
            signatoryMembershipIds = Set.copyOf(signatoryMembershipIds);
        }
    }

    /** The roles one membership had before and after the access transfer. */
    public record AccessChange(UUID membershipId, Set<Role> rolesBefore, Set<Role> rolesAfter, Instant changedAt) {

        public AccessChange {
            rolesBefore = Set.copyOf(rolesBefore);
            rolesAfter = Set.copyOf(rolesAfter);
        }
    }

    /** An incoming committee member confirming receipt of a pack version. */
    public record Acknowledgement(UUID membershipId, int packVersion, Instant acknowledgedAt) {}
}
