package com.societix.platform.authorization;

/**
 * A member's relationship to a unit on a date: ownership, or one of the residence relationships.
 * {@link #UNVERIFIED_OWNER} is ownership inferred from an owner's stay before SOC-17 that the Secretary
 * has not confirmed yet.
 */
public enum UnitRelationshipKind {
    OWNER,
    UNVERIFIED_OWNER,
    OWNER_RESIDENT,
    TENANT,
    FAMILY,
    CARETAKER
}
