package com.societix.platform.authorization;

/** What a member wants to do with a unit, checked by {@link UnitAccessPolicy} (SOC-19). */
public enum UnitPurpose {
    VIEW_DUES,
    PAY,
    APPROVE_VISITOR,
    RAISE_TICKET,
    BOOK,
    MANAGE_VEHICLES,
    VOTE
}
