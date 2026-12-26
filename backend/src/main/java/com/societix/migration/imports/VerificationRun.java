package com.societix.migration.imports;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** One verification run of an import job (SOC-202). */
record VerificationRun(
        UUID id,
        UUID jobId,
        int runNumber,
        Status status,
        long version,
        String fileSha256,
        LocalDate openingDate,
        LocalDate lastDate,
        LocalDate runOn,
        int lineCount,
        int matchedCount,
        int mismatchedCount,
        int unverifiableCount,
        UUID createdBy,
        Instant createdAt,
        UUID acceptedBy,
        Instant acceptedAt,
        String acceptanceReason,
        boolean latest) {

    enum Status {
        /** Every line matched. */
        VERIFIED,
        /** At least one line is mismatched or unverifiable. */
        MISMATCHED,
        /** Mismatched, and a treasurer recorded why the differences are accepted. */
        ACCEPTED
    }

    /** Whether this run lets the import count as verified: matched, or accepted with a reason. */
    boolean verifiedOutcome() {
        return status == Status.VERIFIED || status == Status.ACCEPTED;
    }
}
