package com.societix.treasury.domain;

public class PayoutAuthorizationException extends RuntimeException {

    public PayoutAuthorizationException() {
        super("A valid society user and tenant are required");
    }
}
