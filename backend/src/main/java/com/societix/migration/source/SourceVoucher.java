package com.societix.migration.source;

import java.time.LocalDate;
import java.util.List;

/**
 * A voucher read from a source file. A voucher only appears here when its debits equal its credits;
 * one that does not balance is reported as a {@link ReadError} instead.
 *
 * @param sourceKey stable identifier: the Tally GUID (else REMOTEID); for a sheet, derived from
 *     voucher type, voucher number and date
 * @param cancelled true for a voucher the source marks cancelled; it is kept as source data and must
 *     not be posted
 */
public record SourceVoucher(
        String sourceKey,
        String type,
        String number,
        LocalDate date,
        String narration,
        boolean cancelled,
        List<SourceVoucherLine> lines) {

    public SourceVoucher {
        lines = List.copyOf(lines);
    }

    public long totalDebitMinor() {
        return lines.stream().mapToLong(SourceVoucherLine::debitMinor).sum();
    }

    public long totalCreditMinor() {
        return lines.stream().mapToLong(SourceVoucherLine::creditMinor).sum();
    }
}
