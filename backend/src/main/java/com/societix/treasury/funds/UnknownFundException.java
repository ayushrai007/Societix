package com.societix.treasury.funds;

import java.util.List;

/** One or more account codes that are not active fund accounts of the society. */
public class UnknownFundException extends RuntimeException {

    private final transient List<String> accountCodes;

    public UnknownFundException(List<String> accountCodes) {
        super("Not an active fund account of the society: " + String.join(", ", accountCodes));
        this.accountCodes = List.copyOf(accountCodes);
    }

    public List<String> accountCodes() {
        return accountCodes;
    }
}
