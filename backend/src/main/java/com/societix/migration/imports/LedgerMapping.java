package com.societix.migration.imports;

import java.util.UUID;

/**
 * One source ledger of a job and its mapping; {@code target} is null while unmapped.
 *
 * @param voucherCount how many postable vouchers use the ledger
 * @param profitAndLoss whether the reader recognised it as the ledger that carries the accumulated surplus
 *     or deficit ({@link com.societix.migration.source.ProfitAndLossLedger})
 */
public record LedgerMapping(
        String sourceName,
        long openingBalanceMinor,
        int voucherCount,
        MappingTarget target,
        String accountCode,
        UUID unitId,
        String billHead,
        boolean profitAndLoss) {

    /** A ledger with a balance or with vouchers must be mapped before the commit. */
    public boolean required() {
        return openingBalanceMinor != 0 || voucherCount > 0;
    }

    public boolean mapped() {
        return target != null;
    }
}
