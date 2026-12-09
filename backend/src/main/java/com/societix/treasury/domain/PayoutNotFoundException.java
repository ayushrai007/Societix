package com.societix.treasury.domain;

public class PayoutNotFoundException extends RuntimeException {

    public PayoutNotFoundException() {
        super("Payout was not found");
    }
}
