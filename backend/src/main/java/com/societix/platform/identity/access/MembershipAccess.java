package com.societix.platform.identity.access;

import com.societix.platform.identity.domain.Role;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Reads society memberships and moves committee access between them. */
public interface MembershipAccess {

    /** The caller's approved membership in the society, from the token's {@code userId} claim. */
    Optional<UUID> approvedMembershipOf(UUID societyId, UUID userId);

    /**
     * Confirms every id is an approved resident membership of the society.
     *
     * @throws MembershipAccessException if any id is unknown in this society, not approved, or not a
     *     resident membership
     */
    void requireApprovedResidents(UUID societyId, Collection<UUID> membershipIds);

    /**
     * Confirms no id holds the ACCOUNTANT role, so none of them can take a committee seat (SOC-51: an
     * accountant never also approves or executes money commands).
     *
     * @throws MembershipAccessException if any of them is an accountant
     */
    void requireNoAccountants(UUID societyId, Collection<UUID> membershipIds);

    /** The committee roles each approved membership currently holds; members without one are absent. */
    Map<UUID, Set<Role>> currentCommitteeRoles(UUID societyId);

    /**
     * Makes {@code incomingCommitteeRoles} the society's only committee access, in the caller's
     * transaction.
     *
     * <p>Every approved membership loses the committee roles it is not given here and gains the ones
     * it is; roles outside {@link Role#COMMITTEE_ROLES} are kept. Each changed membership gets a new
     * authorization version, so its existing tokens stop working at once, and a claims-sync outbox
     * event in the same transaction.
     *
     * @param incomingCommitteeRoles membership id to the committee roles it must hold; at least one
     *     membership must hold {@link Role#SECRETARY}
     * @throws MembershipAccessException if a membership is not an approved resident, a role is not a
     *     committee role, or no secretary remains
     */
    CommitteeAccessTransfer transferCommitteeAccess(UUID societyId, Map<UUID, Set<Role>> incomingCommitteeRoles);
}
