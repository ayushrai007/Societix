package com.societix.migration.imports;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.migration.imports.ParallelRunCalculator.Inputs;
import com.societix.migration.imports.ParallelRunCalculator.Line;
import com.societix.migration.imports.ParallelRunCalculator.Reason;
import com.societix.migration.imports.ParallelRunCalculator.Totals;
import com.societix.migration.imports.VerificationCalculator.LineStatus;
import com.societix.migration.source.SourceVoucher;
import com.societix.migration.source.SourceVoucherLine;
import com.societix.treasury.posting.HistoryLedgerReads.DailyTotal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** SOC-203: the per-account general-ledger comparison of a parallel run, without a database. */
class ParallelRunCalculatorTest {

    /** The cut-over date is 2025-03-31, so the run compares from 2025-04-01. */
    private static final LocalDate FROM = LocalDate.of(2025, 4, 1);
    private static final LocalDate THROUGH = LocalDate.of(2025, 4, 10);

    private static final Map<String, String> MAPPING = Map.of("Bank", "B", "Dues", "D", "Fund", "F");

    /** The old system: books open on 2025-03-01 with Bank 1,000 Dr and Fund 1,000 Cr. */
    private static final Map<String, Long> OPENING = Map.of("Bank", 1_000L, "Fund", -1_000L);

    private static SourceVoucher receipt(String key, LocalDate date, long amount) {
        return new SourceVoucher(key, "Receipt", key, date, null, false, List.of(
                new SourceVoucherLine("Bank", amount, 0), new SourceVoucherLine("Dues", 0, amount)));
    }

    /** A 300 receipt before the cut-over (already imported), 500 inside the range and 900 after it. */
    private static final List<SourceVoucher> VOUCHERS = List.of(
            receipt("v-1", LocalDate.of(2025, 3, 20), 300),
            receipt("v-2", LocalDate.of(2025, 4, 5), 500),
            receipt("v-3", LocalDate.of(2025, 4, 20), 900));

    /** Societix: the imported history rolled up to 2025-03-31 (with gross amounts), then the receipt on 04-05. */
    private static List<DailyTotal> societix() {
        LocalDate rolled = FROM.minusDays(1);
        return new ArrayList<>(List.of(
                new DailyTotal("B", rolled, 1_800, 500, 0, 0, 0),
                new DailyTotal("B", LocalDate.of(2025, 4, 5), 500, 0, 0, 0, 0),
                new DailyTotal("D", rolled, 0, 300, 0, 0, 0),
                new DailyTotal("D", LocalDate.of(2025, 4, 5), 0, 500, 0, 0, 0),
                new DailyTotal("F", rolled, 500, 1_500, 0, 0, 0)));
    }

    private static Inputs inputs(List<DailyTotal> ledger, Map<String, String> mapping, Set<String> existing) {
        return new Inputs(FROM, THROUGH, OPENING, mapping, VOUCHERS, ledger, existing);
    }

    private static Line line(List<Line> lines, String account) {
        return lines.stream().filter(line -> account.equals(line.accountCode())).findFirst().orElseThrow();
    }

    @Test
    void everyAccountMatchesOnOpeningDebitsCreditsAndClosingWithOneLineEach() {
        List<Line> lines = ParallelRunCalculator.compare(inputs(societix(), MAPPING, Set.of("B", "D", "F")));

        assertThat(lines).hasSize(3).allSatisfy(line -> {
            assertThat(line.status()).isEqualTo(LineStatus.MATCHED);
            assertThat(line.reason()).isNull();
            assertThat(line.scope()).isEqualTo(ParallelRunCalculator.Scope.ACCOUNT);
            assertThat(line.difference()).isEqualTo(new Totals(0L, 0L, 0L, 0L));
        });
        // The opening is the balance on the first day: the old system's opening plus its earlier receipt,
        // against Societix's gross history (1,800 Dr, 500 Cr), compared by balance only.
        Line bank = line(lines, "B");
        assertThat(bank.source()).isEqualTo(new Totals(1_300L, 500L, 0L, 1_800L));
        assertThat(bank.societix()).isEqualTo(new Totals(1_300L, 500L, 0L, 1_800L));
        // The receipt after the range is not compared.
        assertThat(line(lines, "D").source()).isEqualTo(new Totals(-300L, 0L, 500L, -800L));
    }

    @Test
    void aSocietixEntryTheOldSystemLacksIsAMismatchOnItsAccountsAndAnUnknownAccountIsNotInSource() {
        List<DailyTotal> ledger = societix();
        // Societix also recorded a 70 bank charge against an account the old system has no ledger for.
        ledger.add(new DailyTotal("B", LocalDate.of(2025, 4, 7), 0, 70, 0, 0, 0));
        ledger.add(new DailyTotal("X", LocalDate.of(2025, 4, 7), 70, 0, 0, 0, 0));

        List<Line> lines = ParallelRunCalculator.compare(inputs(ledger, MAPPING, Set.of("B", "D", "F", "X")));

        Line bank = line(lines, "B");
        assertThat(bank.status()).isEqualTo(LineStatus.MISMATCHED);
        assertThat(bank.reason()).isEqualTo(Reason.AMOUNTS_DIFFER);
        assertThat(bank.difference()).isEqualTo(new Totals(0L, 0L, 70L, -70L));
        Line charges = line(lines, "X");
        assertThat(charges.reason()).isEqualTo(Reason.NOT_IN_SOURCE);
        assertThat(charges.source()).isEqualTo(new Totals(0L, 0L, 0L, 0L));
        assertThat(charges.societix().closingMinor()).isEqualTo(70);
        assertThat(line(lines, "D").status()).isEqualTo(LineStatus.MATCHED);
    }

    @Test
    void anUnmappedLedgerAndAMappedAccountMissingFromTheLedgerAreUnverifiableNotDropped() {
        Map<String, String> mapping = Map.of("Bank", "B", "Dues", "D", "Fund", "GONE");

        List<Line> lines = ParallelRunCalculator.compare(inputs(societix(), mapping, Set.of("B", "D", "F")));

        Line gone = line(lines, "GONE");
        assertThat(gone.status()).isEqualTo(LineStatus.UNVERIFIABLE);
        assertThat(gone.reason()).isEqualTo(Reason.ACCOUNT_NOT_IN_LEDGER);
        assertThat(gone.source().closingMinor()).isEqualTo(-1_000);
        assertThat(gone.societix()).isNull();
        assertThat(gone.difference()).isNull();
        // Societix's fund account is still compared, and nothing in the old system names it.
        assertThat(line(lines, "F").reason()).isEqualTo(Reason.NOT_IN_SOURCE);

        Map<String, String> partial = Map.of("Bank", "B", "Fund", "F");
        Line dues = ParallelRunCalculator.compare(inputs(societix(), partial, Set.of("B", "D", "F"))).stream()
                .filter(line -> "Dues".equals(line.sourceLedger())).findFirst().orElseThrow();
        assertThat(dues.status()).isEqualTo(LineStatus.UNVERIFIABLE);
        assertThat(dues.reason()).isEqualTo(Reason.UNMAPPED_SOURCE_LEDGER);
        assertThat(dues.accountCode()).isNull();
        assertThat(dues.source()).isEqualTo(new Totals(-300L, 0L, 500L, -800L));
    }

    @Test
    void anOpeningThatDiffersShowsOnTheOpeningAndClosingWhileTheMovementsStillMatch() {
        List<DailyTotal> ledger = societix();
        ledger.set(0, new DailyTotal("B", FROM.minusDays(1), 1_850, 500, 0, 0, 0));
        ledger.set(4, new DailyTotal("F", FROM.minusDays(1), 500, 1_550, 0, 0, 0));

        List<Line> lines = ParallelRunCalculator.compare(inputs(ledger, MAPPING, Set.of("B", "D", "F")));

        assertThat(line(lines, "B").difference()).isEqualTo(new Totals(50L, 0L, 0L, 50L));
        assertThat(line(lines, "F").difference()).isEqualTo(new Totals(-50L, 0L, 0L, -50L));
    }

    @Test
    void theLedgerDigestChangesWithAnyTotalAndNotWithTheOrderTheTotalsArrive() {
        List<DailyTotal> ledger = societix();
        String digest = ParallelRunCalculator.ledgerDigest(ledger);
        assertThat(digest).matches("[0-9a-f]{64}");
        assertThat(ParallelRunCalculator.ledgerDigest(ledger.reversed())).isEqualTo(digest);

        List<DailyTotal> moreDebits = new ArrayList<>(ledger);
        DailyTotal first = moreDebits.getFirst();
        moreDebits.set(0, new DailyTotal(first.accountCode(), first.date(), first.debitMinor() + 1, first.creditMinor(),
                0, 0, 0));
        assertThat(ParallelRunCalculator.ledgerDigest(moreDebits)).isNotEqualTo(digest);

        List<DailyTotal> anotherDay = new ArrayList<>(ledger);
        anotherDay.add(new DailyTotal("B", THROUGH, 1, 0, 0, 0, 0));
        assertThat(ParallelRunCalculator.ledgerDigest(anotherDay)).isNotEqualTo(digest);
    }
}
