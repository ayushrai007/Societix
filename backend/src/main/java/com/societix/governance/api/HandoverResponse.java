package com.societix.governance.api;

import com.societix.governance.domain.CommitteeHandover;
import com.societix.governance.internal.CommitteeHandoverService;
import com.societix.platform.identity.domain.Role;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A committee handover with both terms and everything the transfer changed. */
public record HandoverResponse(
        UUID id,
        String status,
        CommitteeTermResponse outgoingCommittee,
        CommitteeTermResponse incomingCommittee,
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

    public record SignatoryPlan(UUID bankAccountId, List<UUID> signatoryMembershipIds) {}

    public record AccessChange(UUID membershipId, List<String> rolesBefore, List<String> rolesAfter, Instant changedAt) {}

    public record Acknowledgement(UUID membershipId, int packVersion, Instant acknowledgedAt) {}

    static HandoverResponse from(CommitteeHandoverService.HandoverView view) {
        CommitteeHandover handover = view.handover();
        return new HandoverResponse(
                handover.id(),
                handover.status().name(),
                CommitteeTermResponse.from(view.outgoing()),
                CommitteeTermResponse.from(view.incoming()),
                handover.createdByMembershipId(),
                handover.createdAt(),
                handover.transferredByMembershipId(),
                handover.transferredAt(),
                handover.transferredPackVersion(),
                handover.cancelledByMembershipId(),
                handover.cancelledAt(),
                handover.signatoryPlan().stream()
                        .map(plan -> new SignatoryPlan(
                                plan.bankAccountId(), plan.signatoryMembershipIds().stream().sorted().toList()))
                        .toList(),
                handover.accessChanges().stream()
                        .map(change -> new AccessChange(
                                change.membershipId(),
                                change.rolesBefore().stream().map(Role::name).sorted().toList(),
                                change.rolesAfter().stream().map(Role::name).sorted().toList(),
                                change.changedAt()))
                        .toList(),
                handover.acknowledgements().stream()
                        .map(ack -> new Acknowledgement(ack.membershipId(), ack.packVersion(), ack.acknowledgedAt()))
                        .toList());
    }
}
