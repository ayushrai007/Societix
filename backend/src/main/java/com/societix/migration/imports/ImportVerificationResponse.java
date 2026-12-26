package com.societix.migration.imports;

import com.societix.platform.approval.ApprovalRound;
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
        Acceptance acceptance,
        SignOff signOff) {

    public record Counts(int lines, int matched, int mismatched, int unverifiable) {}

    /** Who accepted the run's differences, when and why; null unless the run is ACCEPTED. */
    public record Acceptance(UUID acceptedBy, Instant acceptedAt, String reason) {}

    /**
     * The run's latest sign-off round (SOC-114), when its acceptance needed other sign-offs; null when it
     * never did. Decisions go to {@code POST /api/v1/approvals/{roundId}/decisions} with {@code version}.
     */
    public record SignOff(
            UUID roundId,
            String status,
            long version,
            int currentLevel,
            int finalLevel,
            int requiredApprovals,
            int approvalsAtLevel,
            String approverRole,
            UUID approverUserId,
            UUID requestedBy,
            String reason,
            Instant requestedAt) {

        static SignOff from(ApprovalRound round, ImportVerificationRepository.AcceptanceRequest request) {
            return new SignOff(round.id(), round.status().name(), round.version(), round.currentLevel(),
                    round.finalLevel(), round.requiredApprovals(), round.approvalsAtLevel(),
                    round.approverRole() == null ? null : round.approverRole().name(), round.approverUserId(),
                    request == null ? round.makerId() : request.requestedBy(),
                    request == null ? null : request.reason(), request == null ? null : request.requestedAt());
        }
    }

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

    static ImportVerificationResponse from(ImportVerificationService.RunView view) {
        VerificationRun run = view.run();
        return new ImportVerificationResponse(
                run.id(), run.jobId(), run.runNumber(), run.status(), run.version(), run.latest(), run.fileSha256(),
                run.openingDate(), run.lastDate(), run.runOn(),
                new Counts(run.lineCount(), run.matchedCount(), run.mismatchedCount(), run.unverifiableCount()),
                run.createdBy(), run.createdAt(),
                run.acceptedBy() == null ? null
                        : new Acceptance(run.acceptedBy(), run.acceptedAt(), run.acceptanceReason()),
                view.signOff() == null ? null : SignOff.from(view.signOff(), view.request()));
    }
}
