package com.societix.migration.source;

import java.util.List;

/**
 * Everything read from one source file.
 *
 * @param complete false when reading stopped before the end of the file (malformed file, or a size,
 *     element or row limit was reached); the records read so far are returned but must not be committed
 */
public record SourceReadResult(
        List<SourceGroup> groups,
        List<SourceLedger> ledgers,
        List<SourceVoucher> vouchers,
        List<ReadError> errors,
        boolean complete) {

    public SourceReadResult {
        groups = List.copyOf(groups);
        ledgers = List.copyOf(ledgers);
        vouchers = List.copyOf(vouchers);
        errors = List.copyOf(errors);
    }

    /** Sum of all opening balances in paise (debit positive). Zero when the starting balances balance. */
    public long openingBalanceDifferenceMinor() {
        return ledgers.stream().mapToLong(SourceLedger::openingBalanceMinor).sum();
    }

    public boolean hasErrors() {
        return !errors.isEmpty();
    }
}
