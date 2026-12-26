package com.societix.treasury.domain;

public enum PayoutStatus {
    REQUESTED,
    APPROVED,
    /** Handed to the payment aggregator; money has not been confirmed as moved. */
    SUBMITTED,
    /** The payment aggregator confirmed the transfer and the ledger journal is posted. */
    EXECUTED,
    /** A checker declined the request, with a reason (SOC-111). */
    REJECTED,
    /** The maker withdrew the request before approval (SOC-111). */
    CANCELLED,
    /** The provider reported that the money did not move; a posted journal is reversed (SOC-111). */
    FAILED,
    /** The money reached the vendor and came back; the journal is reversed (SOC-111). */
    RETURNED;

    /** True once nothing more can happen to the payout. */
    public boolean closed() {
        return this == REJECTED || this == CANCELLED || this == FAILED || this == RETURNED;
    }
}
