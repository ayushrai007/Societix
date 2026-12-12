package com.societix.treasury.api;

import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;

/** Reads the acting user from the verified token's {@code userId} claim; never from request input. */
final class RequestActor {

    static final String RECORD_KEEPERS = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name())";
    static final String RECORD_READERS = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())";

    private RequestActor() {}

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
}
