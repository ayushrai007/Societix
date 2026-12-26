package com.societix.treasury.posting;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * A check from another module that can hold an accounting period open. The history import (SOC-202)
 * implements it so that a period holding an import that is not yet verified cannot close.
 *
 * <p>It runs inside the close's transaction, with the society already set, when a close starts and when it
 * is confirmed. By then the close holds the society's period lock and the period row. A guard only reads
 * and takes no lock; whatever changes its answer is written under {@link PeriodCloseLock}, so the answer
 * stays true until the close commits.
 */
public interface PeriodCloseGuard {

    /** Why the period from {@code startsOn} to {@code endsOn} cannot close yet, or empty when it can. */
    Optional<String> reasonToKeepOpen(UUID tenantId, LocalDate startsOn, LocalDate endsOn);
}
