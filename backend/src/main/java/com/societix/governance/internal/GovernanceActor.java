package com.societix.governance.internal;

import com.societix.governance.domain.GovernanceException;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.Role;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Resolves the acting member from the verified token's {@code userId} claim. */
@Component
class GovernanceActor {

    private final MembershipAccess memberships;

    GovernanceActor(MembershipAccess memberships) {
        this.memberships = memberships;
    }

    /** The caller's approved membership in the society; a caller without one is refused. */
    UUID membership(UUID societyId, UUID userId) {
        return memberships.approvedMembershipOf(societyId, userId)
                .orElseThrow(() -> GovernanceException.forbidden("An approved society membership is required"));
    }

    /** The committee roles each approved membership holds now, read from the society, not from a token. */
    Map<UUID, Set<Role>> committee(UUID societyId) {
        return memberships.currentCommitteeRoles(societyId);
    }
}
