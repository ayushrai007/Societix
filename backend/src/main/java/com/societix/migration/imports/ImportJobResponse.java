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
        PageResponse<ErrorResponse> errors) {

    public record Counts(
            int ledgers,
            int unmappedRequiredLedgers,
            int vouchers,
            int cancelledVouchers,
            int errors,
            Integer postedJournals,
            Integer alreadyPostedJournals) {}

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
            String billHead) {

        static LedgerResponse from(LedgerMapping ledger) {
            return new LedgerResponse(
                    ledger.sourceName(), ledger.openingBalanceMinor(), ledger.voucherCount(), ledger.required(),
                    ledger.mapped(), ledger.target(), ledger.accountCode(), ledger.unitId(), ledger.billHead());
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
        return new ImportJobResponse(
                job.id(), job.kind(), job.status(), job.version(), job.fileSha256(), job.fileSizeBytes(),
                job.complete(),
                new Counts(job.ledgerCount(), preview.unmappedRequiredCount(), job.voucherCount(),
                        job.cancelledVoucherCount(), job.errorCount(), job.postedJournalCount(),
                        job.alreadyPostedJournalCount()),
                job.openingBalanceDifferenceMinor(), job.firstDate(), job.lastDate(), job.createdBy(),
                job.createdAt(), job.committedBy(), job.committedAt(), ledgers(preview.ledgers()),
                errors(preview.errors()));
    }
}
