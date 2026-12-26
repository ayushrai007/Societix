package com.societix.migration.imports;

import java.util.UUID;

/**
 * One source ledger of a job and its mapping; {@code target} is null while unmapped.
 *
 * @param voucherCount how many postable vouchers use the ledger
 */
public record LedgerMapping(
        String sourceName,
        long openingBalanceMinor,
        int voucherCount,
        MappingTarget target,
        String accountCode,
        UUID unitId,
        String billHead) {

    /** A ledger with a balance or with vouchers must be mapped before the commit. */
    public boolean required() {
        return openingBalanceMinor != 0 || voucherCount > 0;
    }

    public boolean mapped() {
        return target != null;
    }
}
