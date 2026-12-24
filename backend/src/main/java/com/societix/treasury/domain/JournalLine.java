package com.societix.treasury.domain;

import java.math.BigInteger;
import java.util.List;
import java.util.function.ToLongFunction;

/** One side of a journal, in paise. Exactly one of the two amounts is positive; the other is zero. */
public record JournalLine(String accountCode, long debitMinor, long creditMinor, String memo) {

    public JournalLine {
        if (debitMinor < 0 || creditMinor < 0 || (debitMinor == 0) == (creditMinor == 0)) {
            throw new AccountingPeriodRequestException(
                    "Each line needs either a positive debitMinor or a positive creditMinor");
        }
    }

    /** The database checks this again at commit. */
    public static void requireBalanced(List<JournalLine> lines) {
        if (lines.size() < 2
                || !total(lines, JournalLine::debitMinor).equals(total(lines, JournalLine::creditMinor))) {
            throw new AccountingPeriodRequestException(
                    "An adjustment needs at least two lines with equal total debits and credits");
        }
    }

    private static BigInteger total(List<JournalLine> lines, ToLongFunction<JournalLine> amount) {
        return lines.stream().map(line -> BigInteger.valueOf(amount.applyAsLong(line)))
                .reduce(BigInteger.ZERO, BigInteger::add);
    }
}
