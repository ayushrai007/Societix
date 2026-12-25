package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A manual voucher (SOC-109): a treasurer's draft of balanced lines that a different user approves.
 * Approval posts one ledger journal and gives the voucher its number. A voucher is never deleted; a
 * posted one is corrected by a reversing voucher.
 */
public record LedgerVoucher(
        UUID id,
        Type type,
        LocalDate date,
        String narration,
        Status status,
        UUID makerId,
        Instant createdAt,
        UUID reversesVoucherId,
        UUID checkerId,
        Instant decidedAt,
        String rejectionReason,
        UUID ledgerTransactionId,
        LocalDate financialYearStart,
        String voucherNumber,
        UUID reversedByVoucherId,
        List<JournalLine> lines) {

    public enum Status {
        DRAFT,
        POSTED,
        REJECTED
    }

    /** Voucher types, each with its own number series per financial year. */
    public enum Type {
        JOURNAL("JV"),
        PAYMENT("PV"),
        RECEIPT("RV"),
        CONTRA("CV");

        private final String prefix;

        Type(String prefix) {
            this.prefix = prefix;
        }

        /** Such as {@code JV/2026-27/0001}. */
        public String number(LocalDate financialYearStart, int sequence) {
            int year = financialYearStart.getYear();
            return "%s/%d-%02d/%04d".formatted(prefix, year, (year + 1) % 100, sequence);
        }
    }
}
