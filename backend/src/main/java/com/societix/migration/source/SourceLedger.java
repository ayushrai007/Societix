package com.societix.migration.source;

/**
 * A ledger read from a source file.
 *
 * @param openingBalanceMinor opening balance in paise: positive is a debit balance, negative a credit
 *     balance (Tally's own sign is the reverse and is converted on read)
 * @param sourceKey the source's stable identifier (Tally GUID, else REMOTEID)
 */
public record SourceLedger(String name, String parentGroup, long openingBalanceMinor, String sourceKey) {
}
