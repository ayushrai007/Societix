package com.societix.migration.imports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.societix.migration.imports.OpeningLine.Basis;
import com.societix.treasury.posting.HistoryLedgerReads.AccountPosition;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** SOC-200 rule 3 (decided 2026-12-26): a later file's opening balances against the ledger, by basis. */
class LaterFileOpeningTest {

    /**
     * The ledger after one year: bank 1,500 Dr; fund 1,000 Cr; income 500 Cr and expense 200 Dr, all before
     * the year start except 50 of income earned since; a surplus account with 100 Cr from an earlier file.
     */
    private static final List<AccountPosition> LEDGER = List.of(
            new AccountPosition("BANK", "ASSET", 150_000, 145_000),
            new AccountPosition("FUND", "EQUITY", -100_000, -100_000),
            new AccountPosition("INCOME", "INCOME", -50_000, -45_000),
            new AccountPosition("EXPENSE", "EXPENSE", 20_000, 20_000),
            new AccountPosition("SURPLUS", "EQUITY", -10_000, -10_000),
            new AccountPosition("UNUSED", "LIABILITY", 0, 0));

    @Test
    void comparesBalanceSheetAccountsByBalanceIncomeAndExpenseByMovementAndTheSurplusWithTheEarlierYears() {
        assertThat(LaterFileOpening.earlierYearsNet(LEDGER)).isEqualTo(-25_000);
        // Tally's file: income at 50 earned since 1 April, expense restarted at zero, surplus 100 + 250 Cr.
        Map<String, Long> source = Map.of(
                "BANK", 150_000L, "FUND", -100_000L, "INCOME", -5_000L, "SURPLUS", -35_000L, "EXPENSE", 0L);

        List<OpeningLine> lines = LaterFileOpening.compare(source, LEDGER, "SURPLUS");

        assertThat(lines).extracting(OpeningLine::accountCode).containsExactly("BANK", "FUND", "INCOME", "SURPLUS");
        assertThat(lines).allSatisfy(line -> assertThat(line.matched()).isTrue());
        assertThat(lines).extracting(OpeningLine::basis).containsExactly(
                Basis.BALANCE, Basis.BALANCE, Basis.MOVEMENT_SINCE_YEAR_START, Basis.BALANCE_WITH_EARLIER_YEARS_NET);
        assertThat(lines.get(3).ledgerBalanceMinor()).isEqualTo(-35_000);
    }

    @Test
    void anyDifferenceShowsOnItsAccount() {
        Map<String, Long> source = Map.of("BANK", 150_000L, "FUND", -100_000L, "INCOME", -50_000L, "SURPLUS", 10_000L);

        List<OpeningLine> lines = LaterFileOpening.compare(source, LEDGER, "SURPLUS");

        // The file carried income's running balance and the surplus as a debit: both differ.
        assertThat(lines).filteredOn(line -> !line.matched())
                .extracting(OpeningLine::accountCode, OpeningLine::differenceMinor)
                .containsExactly(tuple("INCOME", 45_000L), tuple("SURPLUS", -45_000L));
    }

    @Test
    void withoutASurplusAccountTheEarlierYearsNetIsInNoLine() {
        List<OpeningLine> lines = LaterFileOpening.compare(Map.of("SURPLUS", -10_000L), LEDGER, null);

        assertThat(lines).filteredOn(line -> line.accountCode().equals("SURPLUS")).singleElement()
                .satisfies(line -> {
                    assertThat(line.basis()).isEqualTo(Basis.BALANCE);
                    assertThat(line.matched()).isTrue();
                });
    }

    @Test
    void carriesWhatTheLedgerHoldsBeyondTheComparedAmountsAndItBalances() {
        Map<String, Long> carried = LaterFileOpening.carried(LEDGER, "SURPLUS");

        assertThat(carried).containsExactlyInAnyOrderEntriesOf(
                Map.of("INCOME", -45_000L, "EXPENSE", 20_000L, "SURPLUS", 25_000L));
        assertThat(carried.values().stream().mapToLong(Long::longValue).sum()).isZero();
        // A surplus account with no entries yet is still carried.
        assertThat(LaterFileOpening.carried(LEDGER.subList(0, 4), "NEW-SURPLUS")).containsEntry("NEW-SURPLUS", 25_000L);
    }
}
