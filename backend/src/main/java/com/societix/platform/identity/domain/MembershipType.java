package com.societix.platform.identity.domain;

public enum MembershipType {
    RESIDENT,
    SECURITY_GUARD,
    /** Outsourced society staff (SOC-51): no unit, and only the staff roles. */
    STAFF
}
