package com.societix.treasury.posting;

/** The earlier periods cannot be added: a period is CLOSED, or the plan does not join up. */
public class EarlierPeriodsConflictException extends RuntimeException {

    public EarlierPeriodsConflictException(String message) {
        super(message);
    }
}
