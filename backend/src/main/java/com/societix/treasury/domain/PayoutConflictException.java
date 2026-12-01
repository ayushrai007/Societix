package com.societix.treasury.domain;

public class PayoutConflictException extends RuntimeException {

    public PayoutConflictException(String message) {
        super(message);
    }
}
