package com.societix.governance.domain;

/** A malformed governance request (400). */
public class GovernanceRequestException extends RuntimeException {

    public GovernanceRequestException(String message) {
        super(message);
    }
}
