package com.societix.treasury.domain;

/** A treasury record request that is invalid (400) or conflicts with current state (409). */
public class TreasuryRecordException extends RuntimeException {

    private final boolean conflict;

    private TreasuryRecordException(String message, boolean conflict) {
        super(message);
        this.conflict = conflict;
    }

    public static TreasuryRecordException invalid(String message) {
        return new TreasuryRecordException(message, false);
    }

    public static TreasuryRecordException conflict(String message) {
        return new TreasuryRecordException(message, true);
    }

    public boolean isConflict() {
        return conflict;
    }
}
