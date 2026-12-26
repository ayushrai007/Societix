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
 * @param yearEndClosing true for a year-end closing entry ({@link YearEndClosing}); it is listed in the
 *     import report and must not be posted, because Societix's own period close does that job
 */
public record SourceVoucher(
        String sourceKey,
        String type,
        String number,
        LocalDate date,
        String narration,
        boolean cancelled,
        List<SourceVoucherLine> lines,
        boolean yearEndClosing) {

    public SourceVoucher {
        lines = List.copyOf(lines);
    }

    /** A voucher that is not a year-end closing entry. */
    public SourceVoucher(
            String sourceKey,
            String type,
            String number,
            LocalDate date,
            String narration,
            boolean cancelled,
            List<SourceVoucherLine> lines) {
        this(sourceKey, type, number, date, narration, cancelled, lines, false);
    }

    /** Neither cancelled nor a year-end closing entry: the vouchers an import posts. */
    public boolean postable() {
        return !cancelled && !yearEndClosing;
    }

    public long totalDebitMinor() {
        return lines.stream().mapToLong(SourceVoucherLine::debitMinor).sum();
    }

    public long totalCreditMinor() {
        return lines.stream().mapToLong(SourceVoucherLine::creditMinor).sum();
    }
}
