package com.societix.migration.imports;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** One verification run of an import (SOC-202). */
public record ImportVerificationResponse(
        UUID id,
        UUID importId,
        int runNumber,
        VerificationRun.Status status,
        long version,
        boolean latest,
        String fileSha256,
        LocalDate openingDate,
        LocalDate lastDate,
        LocalDate runOn,
        Counts counts,
        UUID createdBy,
        Instant createdAt,
        Acceptance acceptance) {

    public record Counts(int lines, int matched, int mismatched, int unverifiable) {}

    /** Who accepted the run's differences, when and why; null unless the run is ACCEPTED. */
    public record Acceptance(UUID acceptedBy, Instant acceptedAt, String reason) {}

    /**
     * One line. Amounts are paise and debit positive; a side is null where it cannot be read.
     *
     * @param otherBalanceMinor the ledger balance from entries this import did not post
     * @param differenceMinor ledger balance less source balance
     */
    public record LineResponse(
            int position,
            VerificationCalculator.Checkpoint checkpoint,
            LocalDate fromDate,
            LocalDate asOfDate,
            String accountCode,
            String sourceLedger,
            Amounts source,
            Amounts ledger,
            Long otherBalanceMinor,
            Long differenceMinor,
            VerificationCalculator.LineStatus status,
            VerificationCalculator.Reason reason) {

        static LineResponse from(VerificationLine line) {
            return new LineResponse(
                    line.position(), line.checkpoint(), line.fromDate(), line.asOfDate(), line.accountCode(),
                    line.sourceLedger(),
                    new Amounts(line.sourceDebitMinor(), line.sourceCreditMinor(), line.sourceBalanceMinor()),
                    new Amounts(line.ledgerDebitMinor(), line.ledgerCreditMinor(), line.ledgerBalanceMinor()),
                    line.otherBalanceMinor(), line.differenceMinor(), line.status(), line.reason());
        }
    }

    public record Amounts(Long debitMinor, Long creditMinor, Long balanceMinor) {}

    static ImportVerificationResponse from(VerificationRun run) {
        return new ImportVerificationResponse(
                run.id(), run.jobId(), run.runNumber(), run.status(), run.version(), run.latest(), run.fileSha256(),
                run.openingDate(), run.lastDate(), run.runOn(),
                new Counts(run.lineCount(), run.matchedCount(), run.mismatchedCount(), run.unverifiableCount()),
                run.createdBy(), run.createdAt(),
                run.acceptedBy() == null ? null
                        : new Acceptance(run.acceptedBy(), run.acceptedAt(), run.acceptanceReason()));
    }
}
