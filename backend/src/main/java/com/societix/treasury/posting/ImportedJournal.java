package com.societix.treasury.posting;

import java.time.LocalDate;
import java.util.List;

/**
 * One journal read from another accounting system, to be posted as an {@code ORDINARY} transaction on
 * its own date.
 *
 * @param sourceType the system it came from, such as {@code IMPORT_TALLY}; stored as {@code source_type}
 * @param sourceKey the source's stable key; stored as {@code source_ref} and part of the idempotency key,
 *     so posting the same key again posts nothing
 * @param description a short description without personal data, such as {@code Imported Receipt 12}
 */
public record ImportedJournal(
        String sourceType, String sourceKey, LocalDate date, String description, List<Line> lines) {

    public ImportedJournal {
        lines = List.copyOf(lines);
    }

    /** One side of the journal, in paise. Exactly one amount is positive. */
    public record Line(String accountCode, long debitMinor, long creditMinor) {}

    /** The ledger idempotency key: the source type and key, apart from every other posting path. */
    public String idempotencyKey() {
        return "import:" + sourceType + ":" + sourceKey;
    }
}
