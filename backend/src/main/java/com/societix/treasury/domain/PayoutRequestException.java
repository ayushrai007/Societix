package com.societix.treasury.domain;

public class PayoutRequestException extends RuntimeException {

    public PayoutRequestException(String message) {
        super(message);
    }
}
