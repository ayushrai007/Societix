package com.societix.migration.source;

/**
 * A ledger read from a source file.
 *
 * @param openingBalanceMinor opening balance in paise: positive is a debit balance, negative a credit
 *     balance (Tally's own sign is the reverse and is converted on read)
 * @param sourceKey the source's stable identifier (Tally GUID, else REMOTEID)
 * @param closingBalanceMinor the closing balance the source itself states, in paise and debit positive like
 *     the opening balance, or null when the file states none (SOC-202 compares it with the ledger)
 */
public record SourceLedger(
        String name, String parentGroup, long openingBalanceMinor, String sourceKey, Long closingBalanceMinor) {

    /** A ledger whose file states no closing balance. */
    public SourceLedger(String name, String parentGroup, long openingBalanceMinor, String sourceKey) {
        this(name, parentGroup, openingBalanceMinor, sourceKey, null);
    }
}
