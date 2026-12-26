package com.societix.migration.imports;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * One import job row. {@code openingTreatment}, {@code openingDate} and {@code createdPeriodCount} are set
 * by the commit; they are null before it, and for a job committed before V59.
 */
public record ImportJob(
        UUID id,
        ImportKind kind,
        ImportStatus status,
        long version,
        String fileSha256,
        long fileSizeBytes,
        boolean complete,
        int ledgerCount,
        int voucherCount,
        int cancelledVoucherCount,
        int errorCount,
        long openingBalanceDifferenceMinor,
        LocalDate firstDate,
        LocalDate lastDate,
        UUID createdBy,
        Instant createdAt,
        UUID committedBy,
        Instant committedAt,
        Integer postedJournalCount,
        Integer alreadyPostedJournalCount,
        int closingVoucherCount,
        OpeningTreatment openingTreatment,
        LocalDate openingDate,
        Integer createdPeriodCount) {}
