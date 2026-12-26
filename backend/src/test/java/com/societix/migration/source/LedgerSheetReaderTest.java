package com.societix.migration.source;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class LedgerSheetReaderTest {

    private final LedgerSheetReader reader = new LedgerSheetReader();

    @Test
    void readsACsvWithQuotedCommasContinuationRowsAndCaseInsensitiveHeaders() {
        SourceReadResult result = reader.readCsv(new ByteArrayInputStream(TallyXmlReaderTest.bytes("ledger-sheet.csv")));

        assertThat(result.complete()).isTrue();
        assertThat(result.vouchers()).hasSize(2);

        SourceVoucher receipt = result.vouchers().getFirst();
        assertThat(receipt.sourceKey()).isEqualTo("sheet:Receipt|R-1|2024-04-01");
        assertThat(receipt.date()).isEqualTo(LocalDate.of(2024, 4, 1));
        assertThat(receipt.narration()).isEqualTo("Paid by cheque, thanks");
        assertThat(receipt.lines()).containsExactly(
                new SourceVoucherLine("Bank of India", 150_000, 0),
                new SourceVoucherLine("A-101", 0, 150_000));

        SourceVoucher journal = result.vouchers().get(1);
        assertThat(journal.lines()).containsExactly(
                new SourceVoucherLine("Repairs, Lift", 25_050, 0),
                new SourceVoucherLine("Bank of India", 0, 25_050));
        assertThat(journal.narration()).isEqualTo("Line one\nline two");
    }

    @Test
    void theYearEndClosingColumnOrAClosingVoucherTypeMarksAClosingEntry() {
        String csv = """
                Date,Voucher Type,Voucher No,Ledger,Debit,Credit,Year End Closing
                2025-03-31,Journal,J-9,Maintenance Charges,500.00,,Yes
                ,,,Income and Expenditure,,500.00,
                2025-03-31,Closing Entry,C-1,Maintenance Charges,1.00,,
                ,,,Income and Expenditure,,1.00,
                2025-03-31,Closing Entry,C-2,Maintenance Charges,1.00,,No
                ,,,Income and Expenditure,,1.00,
                2025-03-31,Journal,J-10,Maintenance Charges,1.00,,Yes
                ,,,Income and Expenditure,,1.00,No
                2025-03-31,Journal,J-11,Maintenance Charges,1.00,,Maybe
                ,,,Income and Expenditure,,1.00,
                """;
        SourceReadResult result = reader.readCsv(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.vouchers()).extracting(SourceVoucher::number, SourceVoucher::yearEndClosing)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("J-9", true),
                        org.assertj.core.groups.Tuple.tuple("C-1", true),
                        // The column, when filled in, decides over the voucher type.
                        org.assertj.core.groups.Tuple.tuple("C-2", false));
        assertThat(result.errors()).extracting(ReadError::message).containsExactly(
                "the rows of one voucher disagree on Year End Closing",
                "Year End Closing must be Yes or No");
    }

    @Test
    void unbalancedVouchersAndMalformedAmountsAreErrorRows() {
        // Rows are counted as records, as a spreadsheet shows them: the quoted line break in row 4 is one row.
        SourceReadResult result = reader.readCsv(new ByteArrayInputStream(TallyXmlReaderTest.bytes("ledger-sheet.csv")));

        assertThat(result.errors()).extracting(ReadError::location, ReadError::message).containsExactly(
                org.assertj.core.groups.Tuple.tuple("rows 6-7, voucher number P-1",
                        "debits and credits do not balance: debits 100.00, credits 90.00"),
                org.assertj.core.groups.Tuple.tuple("row 8", "Debit is not a number with at most 2 decimals"),
                org.assertj.core.groups.Tuple.tuple("row 9", "Credit is not a number with at most 2 decimals"));
        assertThat(result.errors().toString()).doesNotContain("cheque");
    }

    @Test
    void readsACsvWithAUtf8ByteOrderMark() {
        SourceReadResult result = reader.readCsv(new ByteArrayInputStream(TallyXmlReaderTest.bytes("ledger-sheet-bom.csv")));

        assertThat(result.errors()).isEmpty();
        assertThat(result.vouchers()).singleElement()
                .satisfies(v -> assertThat(v.sourceKey()).isEqualTo("sheet:Receipt|R-9|2024-04-05"));
    }

    @Test
    void aMissingHeaderColumnStopsTheRead() {
        String csv = "Date,Voucher Type,Ledger,Debit,Credit\n2024-04-01,Receipt,Bank,1,\n";

        SourceReadResult result = reader.readCsv(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.complete()).isFalse();
        assertThat(result.errors()).singleElement()
                .satisfies(e -> assertThat(e.message()).isEqualTo("the header row is missing the columns: voucher no"));
    }

    @Test
    void readsAnXlsxUsingCachedFormulaValuesAndDateCells() throws IOException {
        byte[] file;
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("Ledger");
            CellStyle dateStyle = workbook.createCellStyle();
            dateStyle.setDataFormat(workbook.getCreationHelper().createDataFormat().getFormat("dd-mm-yyyy"));
            header(sheet.createRow(0));
            Row debit = sheet.createRow(1);
            debit.createCell(0).setCellValue(LocalDate.of(2024, 5, 1));
            debit.getCell(0).setCellStyle(dateStyle);
            debit.createCell(1).setCellValue("Receipt");
            debit.createCell(2).setCellValue(17);
            debit.createCell(3).setCellValue("Bank of India");
            debit.createCell(4).setCellFormula("2+2");
            debit.getCell(4).setCellValue(500.25);
            Row credit = sheet.createRow(2);
            credit.createCell(3).setCellValue("A-101");
            credit.createCell(5).setCellValue(500.25);
            workbook.write(out);
            file = out.toByteArray();
        }

        SourceReadResult result = reader.readXlsx(new ByteArrayInputStream(file));

        assertThat(result.errors()).isEmpty();
        assertThat(result.vouchers()).singleElement().satisfies(voucher -> {
            assertThat(voucher.sourceKey()).isEqualTo("sheet:Receipt|17|2024-05-01");
            assertThat(voucher.lines()).as("the formula's cached value is read, never evaluated").containsExactly(
                    new SourceVoucherLine("Bank of India", 50_025, 0),
                    new SourceVoucherLine("A-101", 0, 50_025));
        });
    }

    @Test
    void aZipBombIsRefused() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            byte[] zeros = new byte[1024 * 1024];
            for (int i = 0; i < 20; i++) {
                zip.write(zeros);
            }
            zip.closeEntry();
        }

        SourceReadResult result = reader.readXlsx(new ByteArrayInputStream(out.toByteArray()));

        assertThat(result.complete()).isFalse();
        assertThat(result.vouchers()).isEmpty();
        assertThat(result.errors()).singleElement().satisfies(e -> assertThat(e.message()).contains("zip bomb guard"));
    }

    @Test
    void aFileThatIsNotAWorkbookIsAnError() {
        SourceReadResult result = reader.readXlsx(new ByteArrayInputStream("not a zip".getBytes(StandardCharsets.UTF_8)));

        assertThat(result.complete()).isFalse();
        assertThat(result.errors()).extracting(ReadError::message).containsExactly("the file is not a readable .xlsx workbook");
    }

    private static void header(Row row) {
        String[] names = {"Date", "Voucher Type", "Voucher No", "Ledger", "Debit", "Credit", "Narration"};
        for (int i = 0; i < names.length; i++) {
            row.createCell(i).setCellValue(names[i]);
        }
    }
}
