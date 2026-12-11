package com.societix.governance.domain;

/** A general meeting of the society's members. */
public enum MeetingType {
    AGM("Annual General Meeting"),
    EGM("Extraordinary General Meeting");

    private final String displayName;

    MeetingType(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }
}
