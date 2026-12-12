package com.societix.governance.api;

import com.societix.governance.domain.GovernanceException;
import com.societix.platform.identity.domain.Role;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

/** Request facts taken only from the verified token, plus the role expressions governance uses. */
final class GovernanceRequest {

    private static final String ROLE = "T(com.societix.platform.identity.domain.Role).";

    static final String SECRETARY = "hasRole(" + ROLE + "SECRETARY.name())";
    static final String COMMITTEE = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE + "TREASURER.name(), "
            + ROLE + "COMMITTEE_MEMBER.name())";
    static final String COMMITTEE_OR_AUDITOR = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE
            + "TREASURER.name(), " + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "AUDITOR.name())";
    static final String RESIDENTS_COMMITTEE_OR_AUDITOR = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE
            + "TREASURER.name(), " + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "OWNER.name(), " + ROLE
            + "TENANT.name(), " + ROLE + "AUDITOR.name())";
    static final String TICKET_RAISERS = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE + "TREASURER.name(), "
            + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "OWNER.name(), " + ROLE + "TENANT.name(), " + ROLE
            + "GUARD.name())";
    static final String TICKET_READERS = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE + "TREASURER.name(), "
            + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "OWNER.name(), " + ROLE + "TENANT.name(), " + ROLE
            + "GUARD.name(), " + ROLE + "AUDITOR.name())";

    static final int MAX_PAGE_SIZE = 100;

    private GovernanceRequest() {}

    static UUID userId(Jwt jwt) {
        if (jwt == null || jwt.getClaimAsString("userId") == null) {
            throw new AccessDeniedException("A valid society user is required");
        }
        try {
            return UUID.fromString(jwt.getClaimAsString("userId"));
        } catch (IllegalArgumentException exception) {
            throw new AccessDeniedException("A valid society user is required");
        }
    }

    static boolean has(Authentication authentication, Role role) {
        return authentication != null
                && authentication.getAuthorities().stream()
                        .anyMatch(authority -> role.authority().equals(authority.getAuthority()));
    }

    static boolean committeeOrAuditor(Authentication authentication) {
        return has(authentication, Role.AUDITOR) || Role.COMMITTEE_ROLES.stream().anyMatch(role -> has(authentication, role));
    }

    static void requireValidPage(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw GovernanceException.invalid("Page must be 0 or more and size between 1 and " + MAX_PAGE_SIZE);
        }
    }
}
