package com.societix.treasury.domain;

/** No open accounting period accepts the payout's journal or its reversal ({@code 409}). */
public class PayoutPeriodClosedException extends PayoutConflictException {

    public PayoutPeriodClosedException(String message) {
        super(message);
    }
}
