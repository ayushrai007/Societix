package com.societix.migration.imports;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * One parallel run (SOC-203): from the day after the cut-over date to its end date, the old system and
 * Societix both keep the books, and the old system's figures are compared, never imported.
 *
 * @param latestComparison the run's latest comparison, or null before the first
 */
record ParallelRun(
        UUID id,
        UUID importJobId,
        Status status,
        long version,
        LocalDate cutoverDate,
        LocalDate startsOn,
        LocalDate endsOn,
        UUID startedBy,
        Instant startedAt,
        LocalDate switchedOverOn,
        UUID switchedOverBy,
        Instant switchedOverAt,
        LatestComparison latestComparison) {

    /** How long a run lasts unless the society picks another end date, counting its first day. */
    static final int DEFAULT_LENGTH_DAYS = 30;

    enum Status {
        /** Both systems run; comparisons may be uploaded and the end date changed. */
        RUNNING,
        /** The society switched over; only the switch-over date was recorded. */
        SWITCHED_OVER
    }

    /**
     * @param ledgerDigest the digest of the Societix totals the comparison read (see
     *     {@link ParallelRunCalculator#ledgerDigest})
     */
    record LatestComparison(
            UUID id, int comparisonNumber, ParallelComparison.Status status, LocalDate throughDate, String ledgerDigest) {}

    /**
     * Whether the latest comparison is clean and runs through exactly the end date. The switch-over also
     * needs the imports verified and the ledger unchanged since that comparison; it checks both itself.
     */
    boolean readyToSwitchOver() {
        return status == Status.RUNNING && latestComparison != null
                && latestComparison.status() == ParallelComparison.Status.CLEAN
                && latestComparison.throughDate().equals(endsOn);
    }
}
