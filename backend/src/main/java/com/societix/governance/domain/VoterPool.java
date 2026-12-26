package com.societix.governance.domain;

/**
 * Who is on a meeting's voter roll (SOC-161). The Secretary picks one for each meeting; the default is
 * {@link #ALL_OWNERS}.
 */
public enum VoterPool {
    /** Approved members who own a flat on the record date, with verified ownership. */
    ALL_OWNERS,
    /** Approved resident members who own a flat or live in one on the record date (tenants and family too). */
    ALL_RESIDENTS,
    /** Approved members who hold the SECRETARY, TREASURER or COMMITTEE_MEMBER role. */
    COMMITTEE_MEMBERS;

    /** Whether the pool can include people who are not members, such as tenants and family. */
    public boolean includesTenants() {
        return this == ALL_RESIDENTS;
    }
}
