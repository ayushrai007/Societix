package com.societix.governance.api;

import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;

/** Governance role rules and the acting user, taken only from the verified token. */
final class GovernanceActor {

    /** Committee members and auditors may read meetings, notice policy and proof of delivery. */
    static final String COMMITTEE_OR_AUDITOR = "hasAnyRole("
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())";

    private GovernanceActor() {}

    static UUID userId(Jwt jwt) {
        String claim = jwt == null ? null : jwt.getClaimAsString("userId");
        if (claim == null) {
            throw new AccessDeniedException("A verified society user is required");
        }
        try {
            return UUID.fromString(claim);
        } catch (IllegalArgumentException exception) {
            throw new AccessDeniedException("A verified society user is required");
        }
    }
}
