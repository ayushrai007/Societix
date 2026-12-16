package com.societix.treasury.domain;

/** The request itself is malformed ({@code 400}). */
public class AccountingPeriodRequestException extends RuntimeException {

    public AccountingPeriodRequestException(String message) {
        super(message);
    }
}
