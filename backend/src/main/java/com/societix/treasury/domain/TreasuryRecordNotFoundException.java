package com.societix.treasury.domain;

/** The vendor contract or bank account does not exist in the request's society. */
public class TreasuryRecordNotFoundException extends RuntimeException {

    public TreasuryRecordNotFoundException(String message) {
        super(message);
    }
}
