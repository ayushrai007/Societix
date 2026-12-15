package com.societix.governance.domain;

/**
 * The society has not confirmed its notice period, so no meeting can be scheduled and no notice issued
 * (422). Nothing is stored or sent.
 */
public class NoticePolicyRequiredException extends RuntimeException {

    public NoticePolicyRequiredException() {
        super("The society's notice period has not been confirmed. The Secretary must set it from the "
                + "society's state co-operative act and bylaws (PUT /api/v1/governance/notice-policy) "
                + "before meetings can be scheduled or notices issued");
    }
}
