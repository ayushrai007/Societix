package com.societix.governance.api;

import com.societix.governance.domain.FolderVisibility;
import com.societix.governance.domain.GovernanceException;
import com.societix.platform.identity.domain.Role;
import java.util.Set;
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

    /** Who may read some society document folder (SOC-165); which folders is decided per role. */
    static final String DOCUMENT_READERS = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE
            + "TREASURER.name(), " + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "OWNER.name(), " + ROLE
            + "TENANT.name(), " + ROLE + "AUDITOR.name())";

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

    /** The folder visibilities the caller's roles may read (SOC-165). */
    static Set<FolderVisibility> readableFolders(Authentication authentication) {
        if (authentication == null) {
            return Set.of();
        }
        return FolderVisibility.readableBy(authentication.getAuthorities().stream()
                .map(authority -> authority.getAuthority())
                .filter(authority -> authority != null && authority.startsWith("ROLE_"))
                .flatMap(authority -> Role.fromClaim(authority.substring("ROLE_".length())).stream())
                .toList());
    }

    static void requireValidPage(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw GovernanceException.invalid("Page must be 0 or more and size between 1 and " + MAX_PAGE_SIZE);
        }
    }
}
