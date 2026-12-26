package com.societix.migration.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/** SOC-203: the old system's trial balance for a parallel-run comparison. */
class TrialBalanceReaderTest {

    private final TrialBalanceReader reader = new TrialBalanceReader();

    private TrialBalanceReader.Result csv(String text) {
        return reader.readCsv(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsDrAndCrBalancesSignedBalancesGroupedAmountsAndChecksTheTotalsRow() {
        TrialBalanceReader.Result result = csv("""
                Particulars,Opening Balance,Debit,Credit,Closing Balance
                Bank,"1,000.00 Dr",500.00,,"1,500.00 Dr"
                Corpus Fund,1000 cr,,,1000.00 Cr
                A-101,,,"500.00",-500
                Grand Total,,500.00,500.00,
                """);

        assertThat(result.complete()).isTrue();
        assertThat(result.errors()).isEmpty();
        assertThat(result.rows()).containsExactly(
                new TrialBalanceReader.Row("Bank", 100_000, 50_000, 0, 150_000),
                new TrialBalanceReader.Row("Corpus Fund", -100_000, 0, 0, -100_000),
                new TrialBalanceReader.Row("A-101", 0, 0, 50_000, -50_000));
    }

    @Test
    void rowsThatDoNotAddUpRepeatedLedgersAndBadAmountsAreErrorsWithoutTheirValues() {
        TrialBalanceReader.Result result = csv("""
                Ledger,Opening,Debits,Credits,Closing
                Bank,100 Dr,50,,140 Dr
                Bank,0,,,0
                Fund,12.345,,,0
                Dues,0,-5,,0
                """);

        // Only the one row that adds up is read; the second Bank row is not a repeat, the first was refused.
        assertThat(result.rows()).extracting(TrialBalanceReader.Row::ledgerName).containsExactly("Bank");
        assertThat(result.errors()).extracting(ReadError::location, ReadError::message).containsExactly(
                tuple("row 2", "the closing balance is not the opening balance plus debits less credits"),
                tuple("row 4", "Opening Balance is not a number with at most 2 decimals, or one followed by Dr or Cr"),
                tuple("row 5", "Debit is negative; put the amount in the other column instead"));
        assertThat(result.errors()).noneMatch(error -> error.message().contains("12.345"));

        TrialBalanceReader.Result repeated = csv("""
                Ledger,Opening Balance,Debit,Credit,Closing Balance
                Bank,0,10,,10
                Bank,0,,10,-10
                """);
        assertThat(repeated.errors()).extracting(ReadError::message)
                .containsExactly("this ledger appears in more than one row");
    }

    @Test
    void aTrialBalanceThatDoesNotBalanceOrWhoseTotalsRowDiffersIsAnError() {
        TrialBalanceReader.Result result = csv("""
                Ledger,Opening Balance,Debit,Credit,Closing Balance
                Bank,100 Dr,50,,150 Dr
                Fund,90 Cr,,40,130 Cr
                Total,,60,40,
                """);

        assertThat(result.errors()).extracting(ReadError::location, ReadError::message).containsExactly(
                tuple("file", "the opening balances do not balance"),
                tuple("file", "the debits do not equal the credits"),
                tuple("row 4", "the totals row is not the sum of the ledger rows"));
    }

    @Test
    void aMissingColumnStopsTheReadAsIncomplete() {
        TrialBalanceReader.Result result = csv("Ledger,Debit,Credit\nBank,1,1\n");

        assertThat(result.complete()).isFalse();
        assertThat(result.errors()).extracting(ReadError::message)
                .containsExactly("the header row is missing the columns: opening balance, closing balance");
    }

    @Test
    void readsTheFirstSheetOfAWorkbook() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet("Trial Balance");
            String[][] rows = {
                {"Ledger", "Opening Balance", "Debit", "Credit", "Closing Balance"},
                {"Bank", "", null, "", "250.5 Dr"},
                {"Income", "", "", null, "250.50 Cr"}};
            for (int r = 0; r < rows.length; r++) {
                Row row = sheet.createRow(r);
                for (int c = 0; c < rows[r].length; c++) {
                    if (rows[r][c] == null) {
                        row.createCell(c).setCellValue(250.5);
                    } else {
                        row.createCell(c).setCellValue(rows[r][c]);
                    }
                }
            }
            workbook.write(out);
        }

        TrialBalanceReader.Result result = reader.readXlsx(new ByteArrayInputStream(out.toByteArray()));

        assertThat(result.errors()).isEmpty();
        assertThat(result.rows()).containsExactly(
                new TrialBalanceReader.Row("Bank", 0, 25_050, 0, 25_050),
                new TrialBalanceReader.Row("Income", 0, 0, 25_050, -25_050));
    }
}
