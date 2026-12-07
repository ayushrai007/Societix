package com.societix.treasury.domain;

/** Raised when derived ledger aggregates violate double-entry accounting. */
public final class FinancialStatementInvariantException extends IllegalStateException {

    public FinancialStatementInvariantException(String message) {
        super(message);
    }
}
