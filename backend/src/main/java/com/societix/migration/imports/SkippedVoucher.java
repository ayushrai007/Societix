package com.societix.migration.imports;

import java.time.LocalDate;

/**
 * A voucher read but not posted, listed in the import report without its narration or amounts.
 *
 * @param reason {@code YEAR_END_CLOSING} (Societix's own period close does that job) or {@code CANCELLED}
 */
public record SkippedVoucher(
        int position, Reason reason, String sourceKey, String voucherType, String voucherNumber, LocalDate date) {

    public enum Reason { YEAR_END_CLOSING, CANCELLED }
}
