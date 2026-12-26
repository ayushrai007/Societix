package com.societix.treasury.posting;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * A check from another module that can hold an accounting period open. The history import (SOC-202)
 * implements it so that a period holding an import that is not yet verified cannot close.
 *
 * <p>It runs inside the close's transaction, with the society already set, when a close starts and when it
 * is confirmed.
 */
public interface PeriodCloseGuard {

    /** Why the period from {@code startsOn} to {@code endsOn} cannot close yet, or empty when it can. */
    Optional<String> reasonToKeepOpen(UUID tenantId, LocalDate startsOn, LocalDate endsOn);
}
