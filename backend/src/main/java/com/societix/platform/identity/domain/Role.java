package com.societix.platform.identity.domain;

import java.util.Optional;

/** Societix roles carried in validated Firebase claims and checked by backend authorization. */
public enum Role {
    PLATFORM_ADMIN,
    SECRETARY,
    TREASURER,
    COMMITTEE_MEMBER,
    OWNER,
    TENANT,
    GUARD,
    AUDITOR,
    /** Runs the building: helpdesk, amenities, assets and gate oversight. No finance (SOC-51). */
    FACILITY_MANAGER,
    /** An outsourced accountant: drafts money commands but never approves or executes one (SOC-51). */
    ACCOUNTANT;

    public String authority() {
        return "ROLE_" + name();
    }

    public boolean isAssignableToSocietyMembership() {
        return this != PLATFORM_ADMIN;
    }

    public static Optional<Role> fromClaim(String roleName) {
        if (roleName == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(valueOf(roleName));
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }
}
