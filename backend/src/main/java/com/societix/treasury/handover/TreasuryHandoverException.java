package com.societix.treasury.handover;

/** A handover asked treasury for a change it cannot make. */
public class TreasuryHandoverException extends RuntimeException {

    public TreasuryHandoverException(String message) {
        super(message);
    }
}
