package com.societix.governance.domain;

/** A meeting of the society's members. Every type is binding: what it decides counts (SOC-161). */
public enum MeetingType {
    AGM("Annual General Meeting"),
    EGM("Extraordinary General Meeting"),
    /** A meeting held to elect the managing committee (SOC-161). */
    COMMITTEE_ELECTION("Committee Election");

    private final String displayName;

    MeetingType(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }

    /** Whether the meeting's decisions are binding, so its voter pool should be the members. */
    public boolean binding() {
        return true;
    }
}
