package com.societix.treasury.posting;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Posts imported history into a society's ledger. Every method joins the caller's transaction, so an
 * import's journals commit together or not at all.
 */
public interface HistoryPostings {

    /**
     * Takes the society's period lock until the transaction ends, so commits of the same society, period
     * closes and period changes run one at a time.
     */
    void lockPeriods(UUID tenantId);

    /**
     * The {@code CLOSED} period of the society that ends first on or after {@code date} (any date when it is
     * null), if any. An import may
     * not create periods or post entries on or before the end of a {@code CLOSED} period (decided 2026-12-26).
     */
    Optional<HistoryLedgerReads.PeriodEnd> closedPeriodEndingOnOrAfter(UUID tenantId, LocalDate date);

    /**
     * The periods that a history whose first date is {@code firstDate} needs before the society's earliest
     * period. Years the society keeps in {@code MANUAL} mode take {@code manualRanges}, in date order; other
     * years are generated in their mode. Nothing is written.
     */
    EarlierPeriods planEarlierPeriods(UUID tenantId, LocalDate firstDate, List<PeriodRange> manualRanges);

    /**
     * Creates the planned periods, with a {@code PERIOD_CREATED} event for each and a
     * {@code treasury.period.created} outbox event for each financial year. Holds the society's period lock.
     *
     * @param importId the import job, named in the events
     * @throws EarlierPeriodsConflictException when the plan adds a period and any period is {@code CLOSED}, or
     *     the plan has a problem
     */
    List<EarlierPeriods.Created> createEarlierPeriods(
            UUID tenantId, UUID actorId, UUID importId, LocalDate firstDate, List<PeriodRange> manualRanges);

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
     * True when the journal's idempotency key was posted with the same date and lines; false when it was not
     * posted, or was posted with different content. Never throws for a conflict, so a caller can ask it in a
     * preview without spoiling its transaction.
     */
    boolean postedWithSameContent(UUID tenantId, ImportedJournal journal);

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
