package com.societix.treasury.posting;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Posts imported history into a society's ledger. Every method joins the caller's transaction, so an
 * import's journals commit together or not at all.
 */
public interface HistoryPostings {

    /** The codes among {@code codes} that are active ledger accounts of the society. */
    Set<String> activeAccountCodes(UUID tenantId, Collection<String> codes);

    /**
     * The earliest of {@code dates} that no {@code OPEN} accounting period accepts, if any. Imports never
     * move an entry to another period (R7.5 does not apply), so such a date blocks the import.
     */
    Optional<LocalDate> firstDateWithoutOpenPeriod(UUID tenantId, Collection<LocalDate> dates);

    /**
     * True when the journal's idempotency key was posted before with the same date and lines, so
     * {@link #post} would return {@link Outcome#ALREADY_POSTED}. Such a journal needs no open period.
     *
     * @throws ImportedJournalConflictException when the key was posted with different content
     */
    boolean alreadyPosted(UUID tenantId, ImportedJournal journal);

    /**
     * Posts the journal, or returns {@link Outcome#ALREADY_POSTED} when its idempotency key was posted
     * before with the same date and lines.
     *
     * @throws ImportedJournalConflictException when the key was posted with different content, or the
     *     journal's date has no open period
     */
    Outcome post(UUID tenantId, UUID postedBy, ImportedJournal journal);

    enum Outcome {
        POSTED,
        ALREADY_POSTED
    }
}
