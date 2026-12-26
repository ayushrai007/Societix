package com.societix.platform.reports.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.platform.reports.ReportFormat;
import com.societix.platform.reports.ReportTable;
import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** SOC-25 export rules: the stamp row and formula-safe cells, in CSV and XLSX. */
class ReportRendererTest {

    private static final ReportRenderer.Stamp STAMP = new ReportRenderer.Stamp("Green Acres CHS", "Day book",
            Instant.parse("2026-12-26T05:30:15.987Z"), "Meera, Treasurer", Map.of("date", "2026-12-25"));
    private static final ReportTable TABLE = new ReportTable(List.of("Description", "Debit (paise)", "Date", "Memo"), List.of(
            Arrays.asList("=HYPERLINK(\"http://evil\")", 1500L, LocalDate.parse("2026-12-25"), null),
            Arrays.asList("+91 98765", new BigInteger("-250000"), null, "@SUM(A1)"),
            Arrays.asList("-2+3", 0, null, "Said \"hello\", twice"),
            Arrays.asList("Plain text", new BigInteger("90071992547409930000"), null, "\tTabbed")));

    // Acceptance: CSV cells starting with =, +, - or @ are prefixed so spreadsheets do not evaluate them.
    @ParameterizedTest
    @ValueSource(strings = {"=1+1", "+1", "-1", "@SUM(A1)", "\tx", "\rx"})
    void textThatASpreadsheetCouldRunGetsAnApostrophe(String text) {
        assertThat(ReportRenderer.neutralise(text)).isEqualTo("'" + text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Lift repair", "5 - 3", "a=b", "'=already"})
    void otherTextIsLeftAsItIs(String text) {
        assertThat(ReportRenderer.neutralise(text)).isEqualTo(text);
    }

    // Acceptance: every export carries a header row with society name, as-of time and requester.
    @Test
    void csvStartsWithTheStampRowAndKeepsNumbersAsNumbers() {
        String csv = new String(ReportRenderer.render(ReportFormat.CSV, STAMP, TABLE), StandardCharsets.UTF_8);
        String[] lines = csv.split("\r\n");

        assertThat(lines[0]).isEqualTo("\uFEFFSociety,Green Acres CHS,Report,Day book,As of,2026-12-26T05:30:15Z,"
                + "Requested by,\"Meera, Treasurer\",Parameters,date=2026-12-25");
        assertThat(lines[1]).isEqualTo("Description,Debit (paise),Date,Memo");
        assertThat(lines[2]).isEqualTo("\"'=HYPERLINK(\"\"http://evil\"\")\",1500,2026-12-25,");
        // A negative amount is a number the report produced, so it stays a number.
        assertThat(lines[3]).isEqualTo("'+91 98765,-250000,,'@SUM(A1)");
        assertThat(lines[4]).isEqualTo("'-2+3,0,,\"Said \"\"hello\"\", twice\"");
        assertThat(lines[5]).isEqualTo("Plain text,90071992547409930000,,'\tTabbed");
        assertThat(lines).hasSize(6);
    }

    @Test
    void xlsxHasTheSameRowsWithTextCellsNeverFormulas() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(
                ReportRenderer.render(ReportFormat.XLSX, STAMP, TABLE)))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(1).getStringCellValue()).isEqualTo("Green Acres CHS");
            assertThat(sheet.getRow(0).getCell(5).getStringCellValue()).isEqualTo("2026-12-26T05:30:15Z");
            assertThat(sheet.getRow(0).getCell(7).getStringCellValue()).isEqualTo("Meera, Treasurer");
            assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("Debit (paise)");

            Row first = sheet.getRow(2);
            assertThat(first.getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(first.getCell(0).getStringCellValue()).isEqualTo("'=HYPERLINK(\"http://evil\")");
            assertThat(first.getCell(1).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(first.getCell(1).getNumericCellValue()).isEqualTo(1500d);
            assertThat(first.getCell(2).getStringCellValue()).isEqualTo("2026-12-25");
            assertThat(first.getCell(3)).isNull();
            assertThat(sheet.getRow(3).getCell(1).getNumericCellValue()).isEqualTo(-250000d);
            assertThat(sheet.getRow(3).getCell(3).getStringCellValue()).isEqualTo("'@SUM(A1)");
            // Too large to keep exactly as a number, so it is written as text.
            assertThat(sheet.getRow(5).getCell(1).getStringCellValue()).isEqualTo("90071992547409930000");
            for (Row row : sheet) {
                row.forEach(cell -> assertThat(cell.getCellType()).isNotEqualTo(CellType.FORMULA));
            }
        }
    }
}
