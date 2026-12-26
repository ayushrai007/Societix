package com.societix.migration.imports;

/**
 * A later file's opening balance for one account against the ledger before its opening date, in paise,
 * debit positive (SOC-200, decided 2026-12-26).
 *
 * @param differenceMinor the ledger balance less the source balance; any non-zero line blocks the commit
 */
public record OpeningLine(String accountCode, long sourceBalanceMinor, long ledgerBalanceMinor, long differenceMinor) {

    public boolean matched() {
        return differenceMinor == 0;
    }
}
