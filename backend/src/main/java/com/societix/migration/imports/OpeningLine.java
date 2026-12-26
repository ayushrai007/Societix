package com.societix.migration.imports;

/**
 * A later file's opening balance for one account against the ledger on its opening date, in paise, debit
 * positive (SOC-200, rule 3 as decided on 2026-12-26).
 *
 * @param basis what the ledger amount is
 * @param ledgerBalanceMinor the ledger amount that the basis compares, not always the account's balance
 * @param differenceMinor the ledger amount less the source balance; any non-zero line blocks the commit
 */
public record OpeningLine(
        String accountCode, Basis basis, long sourceBalanceMinor, long ledgerBalanceMinor, long differenceMinor) {

    public boolean matched() {
        return differenceMinor == 0;
    }

    /** How an account's opening balance is compared, by the account's type in the society's ledger. */
    public enum Basis {
        /** A balance-sheet account: its ledger balance from every entry before the opening date. */
        BALANCE,
        /**
         * An {@code INCOME} or {@code EXPENSE} account: its movement from 1 April of the opening date's financial
         * year to the day before the opening date. Tally restarts these ledgers at zero each year; Societix
         * keeps them running and posts no closing entry (R5.4).
         */
        MOVEMENT_SINCE_YEAR_START,
        /**
         * The surplus account, mapped from the source's Profit &amp; Loss ledger: its ledger balance before the
         * opening date plus the earlier years' net balance of every income and expense account (entries before
         * that 1 April), which is what Tally carries in that ledger.
         */
        BALANCE_WITH_EARLIER_YEARS_NET
    }
}
