package com.societix.migration.imports;

import com.societix.migration.imports.VerificationCalculator.Checkpoint;
import com.societix.migration.imports.VerificationCalculator.LineStatus;
import com.societix.migration.source.SourceVoucher;
import com.societix.migration.source.SourceVoucherLine;
import com.societix.treasury.posting.HistoryLedgerReads.DailyTotal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Compares the old system's figures with Societix's for one range of a parallel run (SOC-203): per account,
 * the general ledger's opening balance on the first day, the debits and credits inside the range and the
 * closing balance on the last day. Pure arithmetic on what the service read: no database, no clock.
 *
 * <p>The per-account amounts come from SOC-202's {@link VerificationCalculator}, run with the range's first
 * day as its opening date, no period ends and every ledger entry on the Societix side (none is set apart as
 * the import's own). Its {@code OPENING} and {@code LAST_DATE} lines for an account are folded into one line
 * here. The opening is compared by balance only, because a trial balance states a net opening while the
 * ledger's history holds gross debits and credits.
 *
 * <p>Every account with Societix entries up to the last day, and every account a mapped old-system ledger
 * with amounts names, gets a line; an old-system ledger with amounts but no mapping gets an
 * {@code UNVERIFIABLE} line. Nothing is left out.
 *
 * <p>Extension point: this is the {@link Scope#ACCOUNT} section of a comparison. Per-member statements of
 * account ({@code MEMBER}) wait for member billing (SOC-101); they add a scope, their own section beside
 * this one and the widened {@code scope} check on {@code parallel_comparison_line}.
 */
final class ParallelRunCalculator {

    private ParallelRunCalculator() {}

    /** Which report a line compares. */
    enum Scope {
        /** The per-account general ledger: opening, debits, credits and closing for the range. */
        ACCOUNT
    }

    enum Reason {
        /** Some of the opening, debits, credits or closing differ. */
        AMOUNTS_DIFFER,
        /** Societix has amounts on an account that no mapped old-system ledger with amounts names. */
        NOT_IN_SOURCE,
        /** A mapped account code is not a ledger account of the society. */
        ACCOUNT_NOT_IN_LEDGER,
        /** An old-system ledger with amounts has no mapping, so it has no Societix account to compare. */
        UNMAPPED_SOURCE_LEDGER
    }

    /**
     * What the service read.
     *
     * @param from the first compared day: the day after the cut-over date
     * @param through the last compared day
     * @param openingByLedger each old-system ledger's opening balance, debit positive, as of the date the
     *     file's entries start from (entries before {@code from} add to it)
     * @param accountOfLedger the account code of every mapped old-system ledger
     * @param vouchers the old system's entries (not cancelled); those after {@code through} are not compared
     * @param ledgerTotals Societix's totals, everything before {@code from} on the day before it
     * @param existingAccounts which of the compared codes are ledger accounts of the society
     */
    record Inputs(
            LocalDate from,
            LocalDate through,
            Map<String, Long> openingByLedger,
            Map<String, String> accountOfLedger,
            List<SourceVoucher> vouchers,
            List<DailyTotal> ledgerTotals,
            Set<String> existingAccounts) {}

    /** Amounts in paise, debit positive; null where that side cannot be read. */
    record Totals(Long openingMinor, Long debitMinor, Long creditMinor, Long closingMinor) {}

    /** One compared line; {@code difference} is Societix less the old system. */
    record Line(
            Scope scope,
            String accountCode,
            String sourceLedger,
            Totals source,
            Totals societix,
            Totals difference,
            LineStatus status,
            Reason reason) {}

    /** The accounts the comparison covers, before the unmapped ledgers; their codes are checked by the service. */
    static Set<String> accountsToCompare(Inputs in) {
        return VerificationCalculator.accountsToCompare(verificationInputs(in));
    }

    static List<Line> compare(Inputs in) {
        Set<String> inSource = mappedAccountsWithAmounts(in);
        Map<String, VerificationCalculator.Line[]> pairs = new LinkedHashMap<>();
        for (VerificationCalculator.Line line : VerificationCalculator.compare(verificationInputs(in))) {
            String key = (line.accountCode() == null ? "" : line.accountCode()) + '\u0000'
                    + (line.sourceLedger() == null ? "" : line.sourceLedger());
            VerificationCalculator.Line[] pair = pairs.computeIfAbsent(key, ignored -> new VerificationCalculator.Line[2]);
            pair[line.checkpoint() == Checkpoint.OPENING ? 0 : 1] = line;
        }
        List<Line> lines = new ArrayList<>();
        for (VerificationCalculator.Line[] pair : pairs.values()) {
            lines.add(fold(pair[0], pair[1], inSource));
        }
        return lines;
    }

    /**
     * The SHA-256, in lower-case hex, of the Societix side a comparison read: every account's debits and
     * credits per date, in account and date order. Ledger entries are append-only and each has a non-zero
     * debit or credit, so any entry added on or before the last compared day changes some account's total
     * for its date (or the total before the range), and with it this digest.
     */
    static String ledgerDigest(List<DailyTotal> ledgerTotals) {
        StringBuilder text = new StringBuilder();
        ledgerTotals.stream()
                .sorted(Comparator.comparing(DailyTotal::accountCode).thenComparing(DailyTotal::date))
                .forEach(total -> text.append(total.accountCode()).append('\u0000').append(total.date()).append('\u0000')
                        .append(total.debitMinor()).append('\u0000').append(total.creditMinor()).append('\n'));
        return HistoryImportService.sha256(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Line fold(VerificationCalculator.Line opening, VerificationCalculator.Line range, Set<String> inSource) {
        Totals source = new Totals(opening.sourceBalanceMinor(), range.sourceDebitMinor(), range.sourceCreditMinor(),
                range.sourceBalanceMinor());
        if (opening.status() == LineStatus.UNVERIFIABLE || range.status() == LineStatus.UNVERIFIABLE) {
            VerificationCalculator.Line unverifiable = opening.status() == LineStatus.UNVERIFIABLE ? opening : range;
            Reason reason = switch (unverifiable.reason()) {
                case ACCOUNT_NOT_IN_LEDGER -> Reason.ACCOUNT_NOT_IN_LEDGER;
                case UNMAPPED_SOURCE_LEDGER -> Reason.UNMAPPED_SOURCE_LEDGER;
                default -> throw new IllegalStateException("unexpected reason " + unverifiable.reason());
            };
            return new Line(Scope.ACCOUNT, range.accountCode(), range.sourceLedger(), source, null, null,
                    LineStatus.UNVERIFIABLE, reason);
        }
        Totals societix = new Totals(opening.ledgerBalanceMinor(), range.ledgerDebitMinor(), range.ledgerCreditMinor(),
                range.ledgerBalanceMinor());
        Totals difference = new Totals(
                Math.subtractExact(societix.openingMinor(), source.openingMinor()),
                Math.subtractExact(societix.debitMinor(), source.debitMinor()),
                Math.subtractExact(societix.creditMinor(), source.creditMinor()),
                Math.subtractExact(societix.closingMinor(), source.closingMinor()));
        boolean matched = difference.openingMinor() == 0 && difference.debitMinor() == 0
                && difference.creditMinor() == 0 && difference.closingMinor() == 0;
        Reason reason = matched ? null
                : inSource.contains(range.accountCode()) ? Reason.AMOUNTS_DIFFER : Reason.NOT_IN_SOURCE;
        return new Line(Scope.ACCOUNT, range.accountCode(), null, source, societix, difference,
                matched ? LineStatus.MATCHED : LineStatus.MISMATCHED, reason);
    }

    /**
     * SOC-202's inputs for one range: the opening date is the range's first day, there are no period ends
     * and no stated closings, and every account with Societix entries is compared, as the import's own
     * accounts are there.
     */
    private static VerificationCalculator.Inputs verificationInputs(Inputs in) {
        Set<String> ledgerAccounts = new TreeSet<>();
        in.ledgerTotals().forEach(total -> ledgerAccounts.add(total.accountCode()));
        return new VerificationCalculator.Inputs(
                in.from(), in.through(), List.of(), in.openingByLedger(), Map.of(), false, in.accountOfLedger(),
                in.vouchers(), ledgerAccounts, in.existingAccounts(), in.ledgerTotals());
    }

    private static Set<String> mappedAccountsWithAmounts(Inputs in) {
        Set<String> accounts = new TreeSet<>();
        in.openingByLedger().forEach((ledger, balance) -> {
            if (balance != 0 && in.accountOfLedger().containsKey(ledger)) {
                accounts.add(in.accountOfLedger().get(ledger));
            }
        });
        for (SourceVoucher voucher : in.vouchers()) {
            for (SourceVoucherLine line : voucher.lines()) {
                if ((line.debitMinor() != 0 || line.creditMinor() != 0) && in.accountOfLedger().containsKey(line.ledgerName())) {
                    accounts.add(in.accountOfLedger().get(line.ledgerName()));
                }
            }
        }
        return accounts;
    }
}
