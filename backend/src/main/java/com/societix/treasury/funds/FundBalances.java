package com.societix.treasury.funds;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Live fund balances from the treasury ledger (SOC-163). A fund is a ledger account marked {@code is_fund}
 * (equity, credit-normal), such as 3100 Sinking Fund. Its balance is the credits less the debits of every
 * posted entry on that account, computed by the database function {@code ledger_fund_balance}, the same one
 * the governance guard uses when it freezes a resolution's opening balance. Every call runs in the caller's
 * transaction, under the society bound for row-level security, and reads the ledger again: nothing is cached.
 */
public interface FundBalances {

    /**
     * The active fund accounts with these codes and their balances now, in code order.
     *
     * @throws UnknownFundException naming every code that is not an active fund account of the society
     */
    Snapshot activeFunds(UUID societyId, Collection<String> accountCodes);

    /**
     * The balances now of fund accounts already named by id (an account that has since become inactive is
     * still read), in code order. An id that is not a fund account of the society is left out.
     */
    Snapshot balances(UUID societyId, Collection<Long> accountIds);

    /** One fund account and its balance in paise. */
    record Fund(long accountId, String accountCode, String accountName, long balanceMinor) {}

    /** Balances read together, as of the database time of the read. */
    record Snapshot(Instant asOf, List<Fund> funds) {

        public Snapshot {
            funds = List.copyOf(funds);
        }
    }
}
