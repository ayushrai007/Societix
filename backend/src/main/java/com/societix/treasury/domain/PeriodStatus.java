package com.societix.treasury.domain;

public enum PeriodStatus {
    /** Accepts ordinary entries and adjustments. */
    OPEN,
    /** Being closed: accepts adjustments only. */
    CLOSING,
    /** Accepts nothing. */
    CLOSED;

    public boolean accepts(EntryKind entryKind) {
        return this == OPEN || (this == CLOSING && entryKind == EntryKind.ADJUSTMENT);
    }
}
