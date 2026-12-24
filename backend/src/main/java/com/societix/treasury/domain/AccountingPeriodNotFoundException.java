package com.societix.treasury.domain;

/** The period or request does not exist in the caller's society ({@code 404}). */
public class AccountingPeriodNotFoundException extends RuntimeException {

    public AccountingPeriodNotFoundException(String message) {
        super(message);
    }
}
