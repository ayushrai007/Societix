package com.societix.migration.imports;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** An import job with its counts, the first page of its ledgers and the first page of its errors. */
public record ImportJobResponse(
        UUID id,
        ImportKind kind,
        ImportStatus status,
        long version,
        String fileSha256,
        long fileSizeBytes,
        boolean complete,
        Counts counts,
        long openingBalanceDifferenceMinor,
        LocalDate firstDate,
        LocalDate lastDate,
        UUID createdBy,
        Instant createdAt,
        UUID committedBy,
        Instant committedAt,
        PageResponse<LedgerResponse> ledgers,
        PageResponse<ErrorResponse> errors,
        PageResponse<SkippedVoucher> skippedVouchers,
        PlanResponse plan) {

    /**
     * What the commit would do now, or what it did.
     *
     * @param createdPeriods how many earlier periods the commit created; null before it
     * @param earlierYearsNetMinor for a later file, the ledger's income and expense accounts' net balance from
     *     before the file's financial year, debit positive (a surplus is negative); null otherwise
     * @param blockers why the commit would be refused now
     * @param notices what the commit still checks that the preview cannot, without the file
     */
    public record PlanResponse(
            LocalDate openingDate,
            OpeningTreatment openingTreatment,
            int openingDifferences,
            Integer createdPeriods,
            PageResponse<PeriodResponse> earlierPeriods,
            PageResponse<OpeningLine> openingComparison,
            Long earlierYearsNetMinor,
            List<String> blockers,
            List<String> notices) {}

    public record PeriodResponse(LocalDate startsOn, LocalDate endsOn, String mode, Long periodId) {}

    static PageResponse<PeriodResponse> periods(HistoryImportService.Page<PlannedPeriod> page) {
        return new PageResponse<>(
                page.items().stream().map(period -> new PeriodResponse(
                        period.startsOn(), period.endsOn(), period.mode(), period.periodId())).toList(),
                page.nextCursor());
    }

    static <T> PageResponse<T> page(HistoryImportService.Page<T> page) {
        return new PageResponse<>(page.items(), page.nextCursor());
    }

    public record Counts(
            int ledgers,
            int unmappedRequiredLedgers,
            int vouchers,
            int cancelledVouchers,
            int errors,
            Integer postedJournals,
            Integer alreadyPostedJournals,
            int yearEndClosingVouchers) {}

    public record PageResponse<T>(List<T> items, String nextCursor) {}

    public record LedgerResponse(
            String sourceLedger,
            long openingBalanceMinor,
            int voucherCount,
            boolean required,
            boolean mapped,
            MappingTarget targetKind,
            String accountCode,
            UUID unitId,
            String billHead,
            boolean profitAndLoss) {

        static LedgerResponse from(LedgerMapping ledger) {
            return new LedgerResponse(
                    ledger.sourceName(), ledger.openingBalanceMinor(), ledger.voucherCount(), ledger.required(),
                    ledger.mapped(), ledger.target(), ledger.accountCode(), ledger.unitId(), ledger.billHead(),
                    ledger.profitAndLoss());
        }
    }

    public record ErrorResponse(String location, String message) {}

    static PageResponse<LedgerResponse> ledgers(HistoryImportService.Page<LedgerMapping> page) {
        return new PageResponse<>(page.items().stream().map(LedgerResponse::from).toList(), page.nextCursor());
    }

    static PageResponse<ErrorResponse> errors(HistoryImportService.Page<ImportJobRepository.ErrorRow> page) {
        return new PageResponse<>(
                page.items().stream().map(row -> new ErrorResponse(row.location(), row.message())).toList(),
                page.nextCursor());
    }

    static ImportJobResponse from(HistoryImportService.Preview preview) {
        ImportJob job = preview.job();
        HistoryImportService.Plan plan = preview.plan();
        return new ImportJobResponse(
                job.id(), job.kind(), job.status(), job.version(), job.fileSha256(), job.fileSizeBytes(),
                job.complete(),
                new Counts(job.ledgerCount(), preview.unmappedRequiredCount(), job.voucherCount(),
                        job.cancelledVoucherCount(), job.errorCount(), job.postedJournalCount(),
                        job.alreadyPostedJournalCount(), job.closingVoucherCount()),
                job.openingBalanceDifferenceMinor(), job.firstDate(), job.lastDate(), job.createdBy(),
                job.createdAt(), job.committedBy(), job.committedAt(), ledgers(preview.ledgers()),
                errors(preview.errors()), page(preview.skippedVouchers()),
                new PlanResponse(plan.openingDate(), plan.openingTreatment(), plan.openingDifferences(),
                        job.createdPeriodCount(), periods(plan.earlierPeriods()), page(plan.openingComparison()),
                        plan.earlierYearsNetMinor(), plan.blockers(), plan.notices()));
    }
}
