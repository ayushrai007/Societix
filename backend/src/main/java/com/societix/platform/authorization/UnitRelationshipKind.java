package com.societix.platform.authorization;

/** A member's relationship to a unit on a date: ownership, or one of the residence relationships. */
public enum UnitRelationshipKind {
    OWNER,
    OWNER_RESIDENT,
    TENANT,
    FAMILY,
    CARETAKER
}
