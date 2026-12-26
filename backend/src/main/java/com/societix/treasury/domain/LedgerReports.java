package com.societix.treasury.domain;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Read-only ledger reports (SOC-110). Amounts are in paise; a balance is on the account's normal side. */
public final class LedgerReports {

    private LedgerReports() {}

    /** One account's identity in a report. */
    public record Account(String code, String name, String type) {}

    /** One ledger line, with the account's balance after it. */
    public record LedgerLine(
            long entryId,
            LocalDate date,
            UUID transactionId,
            String description,
            BigInteger debitMinor,
            BigInteger creditMinor,
            String memo,
            BigInteger runningBalanceMinor) {}

    /** A page of one account's ledger. {@code nextCursor} is null on the last page. */
    public record GeneralLedger(
            Account account,
            LocalDate from,
            LocalDate to,
            BigInteger openingBalanceMinor,
            BigInteger closingBalanceMinor,
            List<LedgerLine> lines,
            String nextCursor) {}

    /** The cash book or the bank book: every account marked as that book, each with its ledger. */
    public record Book(String book, LocalDate from, LocalDate to, List<GeneralLedger> accounts) {}

    /** One journal of a day, with its lines. */
    public record DayJournal(
            UUID transactionId,
            String description,
            String sourceType,
            Instant postedAt,
            List<DayLine> lines) {}

    public record DayLine(String accountCode, String accountName, BigInteger debitMinor, BigInteger creditMinor, String memo) {}

    public record DayBook(LocalDate date, List<DayJournal> journals, BigInteger totalDebitMinor, BigInteger totalCreditMinor) {}

    /** One fiscal-year trial balance line. */
    public record YearBalance(
            String code,
            String name,
            String type,
            BigInteger openingBalanceMinor,
            BigInteger debitMinor,
            BigInteger creditMinor,
            BigInteger closingBalanceMinor) {}

    public record YearTrialBalance(
            String financialYear,
            LocalDate from,
            LocalDate to,
            List<YearBalance> accounts,
            BigInteger totalDebitMinor,
            BigInteger totalCreditMinor,
            BigInteger totalOpeningDebitMinor,
            BigInteger totalOpeningCreditMinor,
            BigInteger totalClosingDebitMinor,
            BigInteger totalClosingCreditMinor,
            boolean balanced,
            Instant asOf) {}

    /** TDS withheld on executed payouts, by section and the vendor's PAN. */
    public record TdsLine(
            String section,
            UUID vendorId,
            String vendorName,
            String pan,
            long payoutCount,
            BigInteger baseAmountMinor,
            BigInteger tdsWithheldMinor) {}

    public record TdsPayable(LocalDate from, LocalDate to, List<TdsLine> lines, BigInteger totalTdsWithheldMinor) {}

    /** GST by month of the payout date. Output tax waits for billing (SOC-101); it is zero until then. */
    public record GstMonth(String month, BigInteger outputTaxMinor, BigInteger inputTaxMinor, BigInteger netPayableMinor) {}

    public record GstSummary(
            LocalDate from,
            LocalDate to,
            List<GstMonth> months,
            BigInteger totalOutputTaxMinor,
            BigInteger totalInputTaxMinor,
            BigInteger netPayableMinor) {}
}
