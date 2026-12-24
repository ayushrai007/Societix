package com.societix.treasury.domain;

/** The current periods or request state do not allow the action ({@code 409}). */
public class AccountingPeriodConflictException extends RuntimeException {

    public AccountingPeriodConflictException(String message) {
        super(message);
    }
}
