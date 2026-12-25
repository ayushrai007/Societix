package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.HelpdeskException;
import com.societix.platform.identity.domain.Role;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

/** Request facts taken only from the verified token, plus the role expressions the helpdesk uses. */
final class HelpdeskRequest {

    private static final String ROLE = "T(com.societix.platform.identity.domain.Role).";

    static final String COMMITTEE = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE + "TREASURER.name(), "
            + ROLE + "COMMITTEE_MEMBER.name())";
    static final String COMMITTEE_OR_AUDITOR = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE
            + "TREASURER.name(), " + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "AUDITOR.name())";
    static final String TICKET_RAISERS = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE + "TREASURER.name(), "
            + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "OWNER.name(), " + ROLE + "TENANT.name(), " + ROLE
            + "GUARD.name())";
    static final String TICKET_READERS = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE + "TREASURER.name(), "
            + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "OWNER.name(), " + ROLE + "TENANT.name(), " + ROLE
            + "GUARD.name(), " + ROLE + "AUDITOR.name())";

    static final int MAX_PAGE_SIZE = 100;

    private HelpdeskRequest() {}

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

    static boolean committeeOrAuditor(Authentication authentication) {
        return has(authentication, Role.AUDITOR) || Role.COMMITTEE_ROLES.stream().anyMatch(role -> has(authentication, role));
    }

    static boolean committee(Authentication authentication) {
        return Role.COMMITTEE_ROLES.stream().anyMatch(role -> has(authentication, role));
    }

    static void requireValidPage(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw HelpdeskException.invalid("Page must be 0 or more and size between 1 and " + MAX_PAGE_SIZE);
        }
    }

    private static boolean has(Authentication authentication, Role role) {
        return authentication != null
                && authentication.getAuthorities().stream()
                        .anyMatch(authority -> role.authority().equals(authority.getAuthority()));
    }
}
