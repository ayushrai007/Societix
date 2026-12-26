package com.societix.migration.imports;

import java.time.LocalDate;

/** One stored line of a verification run (SOC-202). Amounts are paise, debit positive. */
record VerificationLine(
        int position,
        VerificationCalculator.Checkpoint checkpoint,
        LocalDate fromDate,
        LocalDate asOfDate,
        String accountCode,
        String sourceLedger,
        Long sourceDebitMinor,
        Long sourceCreditMinor,
        Long sourceBalanceMinor,
        Long ledgerDebitMinor,
        Long ledgerCreditMinor,
        Long ledgerBalanceMinor,
        Long otherBalanceMinor,
        Long differenceMinor,
        VerificationCalculator.LineStatus status,
        VerificationCalculator.Reason reason) {}
