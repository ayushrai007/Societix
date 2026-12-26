package com.societix.migration.imports;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.migration.imports.VerificationCalculator.Inputs;
import com.societix.migration.imports.VerificationCalculator.Line;
import com.societix.migration.imports.VerificationCalculator.LineStatus;
import com.societix.migration.imports.VerificationCalculator.Reason;
import com.societix.migration.source.SourceVoucher;
import com.societix.migration.source.SourceVoucherLine;
import com.societix.treasury.posting.HistoryLedgerReads.DailyTotal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** SOC-202: the per-account, per-checkpoint comparison, without a database. */
class VerificationCalculatorTest {

    private static final LocalDate OPEN = LocalDate.of(2025, 3, 30);
    private static final LocalDate LAST = LocalDate.of(2025, 4, 2);

    private static final List<SourceVoucher> VOUCHERS = List.of(
            new SourceVoucher("v-1", "Receipt", "1", LocalDate.of(2025, 3, 31), null, false, List.of(
                    new SourceVoucherLine("Bank", 500, 0), new SourceVoucherLine("Dues", 0, 500))),
            new SourceVoucher("v-2", "Receipt", "2", LAST, null, false, List.of(
                    new SourceVoucherLine("Bank", 200, 0), new SourceVoucherLine("Dues", 0, 200))));

    /** The ledger exactly as the import posted it: opening journal on OPEN, then both vouchers. */
    private static final List<DailyTotal> POSTED = List.of(
            new DailyTotal("B", OPEN, 1_000, 0, 1_000, 0, 0),
            new DailyTotal("B", LocalDate.of(2025, 3, 31), 500, 0, 0, 0, 0),
            new DailyTotal("B", LAST, 200, 0, 0, 0, 0),
            new DailyTotal("D", OPEN, 0, 1_000, 0, 1_000, 0),
            new DailyTotal("D", LocalDate.of(2025, 3, 31), 0, 500, 0, 0, 0),
            new DailyTotal("D", LAST, 0, 200, 0, 0, 0));

    private static Inputs inputs(Set<String> existing, Map<String, Long> stated, boolean anyStated) {
        return new Inputs(OPEN, LAST, List.of(LocalDate.of(2025, 3, 31)), Map.of("Bank", 1_000L, "Dues", -1_000L),
                stated, anyStated, Map.of("Bank", "B", "Dues", "D"), VOUCHERS, Set.of("B", "D"), existing, POSTED);
    }

    @Test
    void everyAccountMatchesAtTheOpeningThePeriodEndAndTheLastDate() {
        List<Line> lines = VerificationCalculator.compare(inputs(Set.of("B", "D"), Map.of(), false));

        assertThat(lines).hasSize(6).allSatisfy(line -> assertThat(line.status()).isEqualTo(LineStatus.MATCHED));
        Line periodEnd = lines.get(2);
        assertThat(periodEnd.checkpoint()).isEqualTo(VerificationCalculator.Checkpoint.PERIOD_END);
        assertThat(periodEnd.accountCode()).isEqualTo("B");
        assertThat(periodEnd.fromDate()).isEqualTo(OPEN);
        // The opening journal belongs to the OPENING line, not to the first window's debits.
        assertThat(periodEnd.ledgerDebitMinor()).isEqualTo(500);
        assertThat(periodEnd.ledgerBalanceMinor()).isEqualTo(1_500);
        Line last = lines.get(4);
        assertThat(last.checkpoint()).isEqualTo(VerificationCalculator.Checkpoint.LAST_DATE);
        assertThat(last.fromDate()).isEqualTo(LocalDate.of(2025, 4, 1));
        assertThat(last.sourceBalanceMinor()).isEqualTo(1_700);
    }

    @Test
    void anAccountMissingFromTheLedgerIsUnverifiableAtEveryCheckpoint() {
        List<Line> lines = VerificationCalculator.compare(inputs(Set.of("B"), Map.of(), false));

        assertThat(lines).filteredOn(line -> "D".equals(line.accountCode())).hasSize(3).allSatisfy(line -> {
            assertThat(line.status()).isEqualTo(LineStatus.UNVERIFIABLE);
            assertThat(line.reason()).isEqualTo(Reason.ACCOUNT_NOT_IN_LEDGER);
            assertThat(line.ledgerBalanceMinor()).isNull();
            assertThat(line.sourceBalanceMinor()).isNotNull();
        });
    }

    @Test
    void aStatedClosingForOnlySomeLedgersOfAnAccountIsUnverifiable() {
        List<Line> lines = VerificationCalculator.compare(inputs(Set.of("B", "D"), Map.of("Bank", 1_700L), true));

        Line bank = lines.stream()
                .filter(line -> line.checkpoint() == VerificationCalculator.Checkpoint.STATED_CLOSING
                        && "B".equals(line.accountCode()))
                .findFirst().orElseThrow();
        assertThat(bank.status()).isEqualTo(LineStatus.MATCHED);
        Line dues = lines.stream()
                .filter(line -> line.checkpoint() == VerificationCalculator.Checkpoint.STATED_CLOSING
                        && "D".equals(line.accountCode()))
                .findFirst().orElseThrow();
        assertThat(dues.status()).isEqualTo(LineStatus.UNVERIFIABLE);
        assertThat(dues.reason()).isEqualTo(Reason.STATED_CLOSING_INCOMPLETE);
        assertThat(dues.ledgerBalanceMinor()).isEqualTo(-1_700);
    }

    @Test
    void entriesThatCancelOutStillShowAsAMismatchInTheirWindow() {
        List<DailyTotal> ledger = new java.util.ArrayList<>(POSTED);
        // Someone posted 300 into and out of the bank on the last date: the balance is unchanged.
        ledger.add(new DailyTotal("B", LAST, 300, 300, 0, 0, 0));
        Inputs in = new Inputs(OPEN, LAST, List.of(), Map.of("Bank", 1_000L, "Dues", -1_000L), Map.of(), false,
                Map.of("Bank", "B", "Dues", "D"), VOUCHERS, Set.of("B", "D"), Set.of("B", "D"), ledger);

        Line bank = VerificationCalculator.compare(in).stream()
                .filter(line -> line.checkpoint() == VerificationCalculator.Checkpoint.LAST_DATE
                        && "B".equals(line.accountCode()))
                .findFirst().orElseThrow();
        assertThat(bank.status()).isEqualTo(LineStatus.MISMATCHED);
        assertThat(bank.differenceMinor()).isZero();
        assertThat(bank.ledgerDebitMinor()).isEqualTo(1_000);
        assertThat(bank.sourceDebitMinor()).isEqualTo(700);
    }

    @Test
    void aLaterFilesCarriedAmountsLineUpTallysRestartedIncomeWithTheLedgersRunningBalance() {
        // Tally: income restarted at zero, the earlier 300 Cr surplus in its Profit & Loss ledger; one 100 receipt.
        LocalDate open = LocalDate.of(2025, 4, 10);
        LocalDate year = LocalDate.of(2025, 4, 1);
        List<SourceVoucher> vouchers = List.of(new SourceVoucher("v-1", "Receipt", "1", open, null, false, List.of(
                new SourceVoucherLine("Bank", 100, 0), new SourceVoucherLine("Income", 0, 100))));
        // The ledger: last year's 300 of income before 1 April, then this file's receipt.
        List<DailyTotal> ledger = List.of(
                new DailyTotal("B", LocalDate.of(2025, 1, 5), 300, 0, 0, 0, 300),
                new DailyTotal("B", open, 100, 0, 0, 0, 0),
                new DailyTotal("I", LocalDate.of(2025, 1, 5), 0, 300, 0, 0, -300),
                new DailyTotal("I", open, 0, 100, 0, 0, 0));
        Map<String, Long> opening = Map.of("Bank", 300L, "Income", 0L, "P&L", -300L);
        Map<String, String> accounts = Map.of("Bank", "B", "Income", "I", "P&L", "S");
        Map<String, Long> carried = LaterFileOpening.carried(List.of(
                new com.societix.treasury.posting.HistoryLedgerReads.AccountPosition("B", "ASSET", 300, 300),
                new com.societix.treasury.posting.HistoryLedgerReads.AccountPosition("I", "INCOME", -300, -300),
                new com.societix.treasury.posting.HistoryLedgerReads.AccountPosition("S", "EQUITY", 0, 0)), "S");
        assertThat(year).isEqualTo(HistoryImportService.financialYearStart(open));

        List<Line> without = VerificationCalculator.compare(new Inputs(open, open, List.of(), opening, Map.of(), false,
                accounts, vouchers, Set.of("B", "I"), Set.of("B", "I", "S"), ledger, true, Map.of()));
        List<Line> with = VerificationCalculator.compare(new Inputs(open, open, List.of(), opening, Map.of(), false,
                accounts, vouchers, Set.of("B", "I"), Set.of("B", "I", "S"), ledger, true, carried));

        // Compared as running balances alone, income and the surplus account differ at every checkpoint.
        assertThat(without).filteredOn(line -> line.status() == LineStatus.MISMATCHED)
                .extracting(Line::accountCode).containsOnly("I", "S");
        assertThat(with).isNotEmpty().allSatisfy(line -> assertThat(line.status()).isEqualTo(LineStatus.MATCHED));
        assertThat(with).filteredOn(line -> line.accountCode().equals("I")
                        && line.checkpoint() == VerificationCalculator.Checkpoint.LAST_DATE)
                .singleElement().satisfies(line -> {
                    assertThat(line.sourceBalanceMinor()).isEqualTo(-400);
                    assertThat(line.ledgerBalanceMinor()).isEqualTo(-400);
                    assertThat(line.sourceCreditMinor()).isEqualTo(100);
                });
    }
}
