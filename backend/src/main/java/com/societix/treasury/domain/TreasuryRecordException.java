package com.societix.treasury.domain;

/** A treasury record request that is invalid (400) or conflicts with current state (409). */
public class TreasuryRecordException extends RuntimeException {

    private final boolean conflict;
    private final boolean stale;

    private TreasuryRecordException(String message, boolean conflict) {
        this(message, conflict, false);
    }

    private TreasuryRecordException(String message, boolean conflict, boolean stale) {
        super(message);
        this.conflict = conflict;
        this.stale = stale;
    }

    /** The command named a version that is no longer current (409 SOC-409-STALE-VERSION). */
    public static TreasuryRecordException staleVersion(String what, long current) {
        return new TreasuryRecordException(
                "The " + what + " has changed; its current version is " + current, true, true);
    }

    public boolean isStale() {
        return stale;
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
