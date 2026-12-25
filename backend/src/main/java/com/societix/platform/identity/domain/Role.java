package com.societix.platform.identity.domain;

import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import org.springframework.modulith.NamedInterface;

/** Societix roles carried in validated Firebase claims and checked by backend authorization. */
@NamedInterface("roles")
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

    /** The roles a society's managing committee holds, and that a committee handover transfers. */
    public static final Set<Role> COMMITTEE_ROLES = Set.copyOf(EnumSet.of(SECRETARY, TREASURER, COMMITTEE_MEMBER));

    /** Roles that approve or execute money commands, which an ACCOUNTANT never also holds (SOC-51). */
    public static final Set<Role> MONEY_CHECKER_ROLES =
            Set.copyOf(EnumSet.of(SECRETARY, TREASURER, COMMITTEE_MEMBER, AUDITOR));

    /** Whether these roles together would let an accountant also approve or execute money commands. */
    public static boolean combineAccountantWithChecker(Set<Role> roles) {
        return roles.contains(ACCOUNTANT) && roles.stream().anyMatch(MONEY_CHECKER_ROLES::contains);
    }

    public boolean isCommitteeRole() {
        return COMMITTEE_ROLES.contains(this);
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
