package com.societix.treasury.domain;

public enum PayoutStatus {
    REQUESTED,
    APPROVED,
    /** Handed to the payment aggregator; money has not been confirmed as moved. */
    SUBMITTED,
    /** The payment aggregator confirmed the transfer and the ledger journal is posted. */
    EXECUTED
}
