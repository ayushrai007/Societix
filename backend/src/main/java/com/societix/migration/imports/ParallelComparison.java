package com.societix.migration.imports;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * One comparison of a parallel run (SOC-203): the old system's figures from one uploaded file against
 * Societix's for the run's first day through {@code throughDate}.
 *
 * @param rangeEntryCount old-system entries in the file dated inside the range; null for a trial balance
 * @param laterEntryCount old-system entries dated after {@code throughDate}, not compared yet; null for a
 *     trial balance
 */
record ParallelComparison(
        UUID id,
        UUID runId,
        int comparisonNumber,
        ParallelSourceKind sourceKind,
        Status status,
        String fileSha256,
        long fileSizeBytes,
        LocalDate fromDate,
        LocalDate throughDate,
        Integer rangeEntryCount,
        Integer laterEntryCount,
        LocalDate comparedOn,
        int lineCount,
        int matchedCount,
        int mismatchedCount,
        int unverifiableCount,
        UUID createdBy,
        Instant createdAt,
        boolean latest) {

    enum Status {
        /** Every line matched. */
        CLEAN,
        /** At least one line is mismatched or unverifiable. */
        DIFFERENCES
    }
}
