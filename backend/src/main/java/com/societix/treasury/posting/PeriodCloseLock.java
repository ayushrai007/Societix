package com.societix.treasury.posting;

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
}
