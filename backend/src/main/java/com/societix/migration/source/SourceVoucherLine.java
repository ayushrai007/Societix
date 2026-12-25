package com.societix.migration.source;

/** One ledger line of a source voucher, in paise. Exactly one of the two amounts is non-zero, or both are zero. */
public record SourceVoucherLine(String ledgerName, long debitMinor, long creditMinor) {
}
