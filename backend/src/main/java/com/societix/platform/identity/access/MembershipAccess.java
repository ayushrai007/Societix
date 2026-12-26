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
     * The caller's approved membership in the society, read under a share lock that holds until the
     * caller's transaction ends, so its status cannot change before the caller commits (SOC-162: a ballot
     * is admitted only for a membership still approved at the moment it is written).
     *
     * <p>The society row is locked {@code FOR KEY SHARE} first and the membership {@code FOR SHARE} after
     * it, the order a suspension takes them in. A suspension already in flight therefore commits first and
     * the answer is empty; one that starts later waits until the caller's transaction ends. Must run
     * inside the caller's transaction.
     */
    Optional<UUID> lockApprovedMembershipOf(UUID societyId, UUID userId);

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

    /**
     * Gives an approved resident membership one committee role, in the caller's transaction (SOC-169
     * leave cover). A membership that already holds it is left as it is. A change gets a new
     * authorization version and a claims-sync outbox event, as a transfer does. A membership that is
     * not an approved resident, for example one suspended since the cover was approved, or that holds
     * the ACCOUNTANT role (SOC-51), is left as it is and the answer says so; nothing is thrown, so the caller's other work in the same transaction
     * still commits.
     *
     * @return whether the role was added (so the caller knows to take it away again later), was
     *     already held, or could not be given
     * @throws MembershipAccessException if the role is not a committee role
     */
    CommitteeGrant grantCommitteeRole(UUID societyId, UUID membershipId, Role role);

    /** The outcome of {@link #grantCommitteeRole}. */
    enum CommitteeGrant { ADDED, ALREADY_HELD, NOT_ELIGIBLE }

    /**
     * Takes one committee role away from a membership, in the caller's transaction. A membership that
     * does not hold it, or is neither approved nor suspended, is left as it is.
     *
     * @return true if the role was removed
     */
    boolean revokeCommitteeRole(UUID societyId, UUID membershipId, Role role);
}
