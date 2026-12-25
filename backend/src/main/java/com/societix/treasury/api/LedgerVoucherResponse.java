package com.societix.treasury.api;

import com.societix.treasury.domain.LedgerVoucher;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A voucher as the API shows it. {@code voucherNumber} and {@code ledgerTransactionId} appear once posted. */
public record LedgerVoucherResponse(
        UUID id,
        LedgerVoucher.Type type,
        LocalDate date,
        String narration,
        LedgerVoucher.Status status,
        String voucherNumber,
        String financialYear,
        UUID makerId,
        Instant createdAt,
        UUID checkerId,
        Instant decidedAt,
        String rejectionReason,
        UUID ledgerTransactionId,
        UUID reversesVoucherId,
        UUID reversedByVoucherId,
        List<LedgerAdjustmentResponse.Line> lines) {

    static LedgerVoucherResponse from(LedgerVoucher voucher) {
        LocalDate year = voucher.financialYearStart();
        return new LedgerVoucherResponse(
                voucher.id(),
                voucher.type(),
                voucher.date(),
                voucher.narration(),
                voucher.status(),
                voucher.voucherNumber(),
                year == null ? null : "%d-%02d".formatted(year.getYear(), (year.getYear() + 1) % 100),
                voucher.makerId(),
                voucher.createdAt(),
                voucher.checkerId(),
                voucher.decidedAt(),
                voucher.rejectionReason(),
                voucher.ledgerTransactionId(),
                voucher.reversesVoucherId(),
                voucher.reversedByVoucherId(),
                voucher.lines().stream()
                        .map(line -> new LedgerAdjustmentResponse.Line(
                                line.accountCode(), line.debitMinor(), line.creditMinor(), line.memo()))
                        .toList());
    }
}
