package com.societix.migration.imports;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** One parallel run (SOC-203). */
public record ParallelRunResponse(
        UUID id,
        ParallelRun.Status status,
        long version,
        UUID importId,
        LocalDate cutoverDate,
        LocalDate startsOn,
        LocalDate endsOn,
        UUID startedBy,
        Instant startedAt,
        LatestComparison latestComparison,
        boolean readyToSwitchOver,
        SwitchOver switchOver) {

    /** The run's latest comparison, which decides whether it may switch over; null before the first. */
    public record LatestComparison(UUID id, int comparisonNumber, ParallelComparison.Status status, LocalDate throughDate) {}

    /** When the society switched over and who did it; null while the run is RUNNING. */
    public record SwitchOver(LocalDate switchedOverOn, UUID switchedOverBy, Instant switchedOverAt) {}

    static ParallelRunResponse from(ParallelRun run) {
        ParallelRun.LatestComparison latest = run.latestComparison();
        return new ParallelRunResponse(
                run.id(), run.status(), run.version(), run.importJobId(), run.cutoverDate(), run.startsOn(),
                run.endsOn(), run.startedBy(), run.startedAt(),
                latest == null ? null : new LatestComparison(
                        latest.id(), latest.comparisonNumber(), latest.status(), latest.throughDate()),
                run.readyToSwitchOver(),
                run.switchedOverOn() == null ? null
                        : new SwitchOver(run.switchedOverOn(), run.switchedOverBy(), run.switchedOverAt()));
    }

    /**
     * One comparison of a run.
     *
     * @param entries old-system entries in the file inside the range and after it; null for a trial balance
     */
    public record ComparisonResponse(
            UUID id,
            UUID runId,
            int comparisonNumber,
            ParallelSourceKind sourceKind,
            ParallelComparison.Status status,
            boolean latest,
            String fileSha256,
            long fileSizeBytes,
            LocalDate fromDate,
            LocalDate throughDate,
            Entries entries,
            LocalDate comparedOn,
            Counts counts,
            UUID createdBy,
            Instant createdAt) {

        static ComparisonResponse from(ParallelComparison comparison) {
            return new ComparisonResponse(
                    comparison.id(), comparison.runId(), comparison.comparisonNumber(), comparison.sourceKind(),
                    comparison.status(), comparison.latest(), comparison.fileSha256(), comparison.fileSizeBytes(),
                    comparison.fromDate(), comparison.throughDate(),
                    comparison.rangeEntryCount() == null ? null
                            : new Entries(comparison.rangeEntryCount(), comparison.laterEntryCount()),
                    comparison.comparedOn(),
                    new Counts(comparison.lineCount(), comparison.matchedCount(), comparison.mismatchedCount(),
                            comparison.unverifiableCount()),
                    comparison.createdBy(), comparison.createdAt());
        }
    }

    /** Old-system entries compared inside the range, and dated after it (not compared yet). */
    public record Entries(int inRange, int afterRange) {}

    public record Counts(int lines, int matched, int mismatched, int unverifiable) {}

    /**
     * One line. Amounts are paise and debit positive; a side is null where it cannot be read, and
     * {@code difference} is Societix less the old system.
     */
    public record LineResponse(
            int position,
            ParallelRunCalculator.Scope scope,
            String accountCode,
            String sourceLedger,
            Totals source,
            Totals societix,
            Totals difference,
            VerificationCalculator.LineStatus status,
            ParallelRunCalculator.Reason reason) {

        static LineResponse from(ParallelComparisonLine stored) {
            ParallelRunCalculator.Line line = stored.line();
            return new LineResponse(stored.position(), line.scope(), line.accountCode(), line.sourceLedger(),
                    Totals.from(line.source()), Totals.from(line.societix()), Totals.from(line.difference()),
                    line.status(), line.reason());
        }
    }

    public record Totals(Long openingMinor, Long debitMinor, Long creditMinor, Long closingMinor) {

        static Totals from(ParallelRunCalculator.Totals totals) {
            return totals == null ? null
                    : new Totals(totals.openingMinor(), totals.debitMinor(), totals.creditMinor(), totals.closingMinor());
        }
    }
}
