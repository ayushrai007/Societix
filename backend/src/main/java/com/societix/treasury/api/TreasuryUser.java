package com.societix.treasury.api;

import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;

final class TreasuryUser {

    private TreasuryUser() {}

    /** The verified token's user, who is compared by id for every maker-checker rule. */
    static UUID id(Jwt jwt) {
        try {
            return UUID.fromString(jwt.getClaimAsString("userId"));
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw new AccessDeniedException("A valid society user is required");
        }
    }
}
