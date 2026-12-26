package com.societix.treasury.posting;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Orders another module's writes with accounting period close (SOC-202).
 *
 * <p>Every close step (start, confirm, reject, an approved reopen) first takes the society's period lock,
 * then locks the period row, and only then asks the {@link PeriodCloseGuard}s. A module that publishes
 * something a guard reads, such as a new verification run of a history import, takes the same lock just
 * before it writes. Each close step therefore either reads that write, because it committed first, or
 * commits before the write is made, because the write waited for it.
 *
 * <p>Lock order: a caller takes its own row locks (such as the import job's) first and this lock after
 * them. A close step takes this lock, then the period row, and its guards only read, so they never wait for
 * another module's row; the two orders cannot wait for each other in a cycle.
 */
public interface PeriodCloseLock {

    /**
     * Waits for any close step of the society that is in progress and keeps new ones out until the
     * caller's transaction ends. Joins the caller's transaction, which must exist.
     */
    void holdCloses(UUID tenantId);

    /**
     * Takes the society's period lock as {@link #holdCloses} does, then locks every period that starts on or
     * before {@code through} and is not {@code CLOSED}, in date order, so that the ledger's entries dated on
     * or before {@code through} stay as they are until the caller's transaction ends (SOC-203).
     *
     * <p>Every posting takes its period's row {@code FOR SHARE} (V17), so this waits for postings in progress
     * in those periods and keeps new ones out. A {@code CLOSED} period accepts no posting, and it can only be
     * reopened under the society's period lock, which the caller now holds. The order (society lock, then
     * period rows by date) is the one every close step uses, and a posting holds no lock that is taken
     * after a period row here, so this cannot wait in a cycle with a close step or a posting. Joins the
     * caller's transaction, which must exist.
     */
    void holdPostingsThrough(UUID tenantId, LocalDate through);
}
