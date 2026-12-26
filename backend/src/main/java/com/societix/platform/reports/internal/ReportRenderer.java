package com.societix.platform.reports.internal;

import com.societix.platform.files.FilePurpose;
import com.societix.platform.reports.ReportFormat;
import com.societix.platform.reports.ReportTable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

/**
 * Writes a report as a CSV or XLSX file under the export rules of docs/api/reports.md: the first row
 * names the society, the report, the as-of time and the requester, and a text cell that a
 * spreadsheet could read as a formula is prefixed with an apostrophe.
 */
final class ReportRenderer {

    /** The largest whole number a spreadsheet keeps exactly. */
    private static final BigInteger EXACT_LIMIT = BigInteger.valueOf(1L << 53);

    private ReportRenderer() {}

    /** Who and what the file is for; it becomes the first row. */
    record Stamp(String society, String report, Instant asOf, String requester, Map<String, String> parameters) {

        List<Object> row() {
            String given = parameters.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                    .collect(Collectors.joining("; "));
            return List.of("Society", society, "Report", report, "As of", asOf.truncatedTo(ChronoUnit.SECONDS).toString(),
                    "Requested by", requester, "Parameters", given);
        }
    }

    static byte[] render(ReportFormat format, Stamp stamp, ReportTable table) {
        if (format == ReportFormat.XLSX && table.rows().size() > SpreadsheetVersion.EXCEL2007.getMaxRows() - 2) {
            throw new TooLarge();
        }
        List<List<Object>> rows = new ArrayList<>(table.rows().size() + 2);
        rows.add(stamp.row());
        rows.add(List.copyOf(table.columns()));
        rows.addAll(table.rows());
        byte[] content = format == ReportFormat.CSV ? csv(rows) : xlsx(rows);
        if (content.length > FilePurpose.REPORT_EXPORT.maxBytes()) {
            throw new TooLarge();
        }
        if (format == ReportFormat.XLSX) {
            checkWorkbookSize(content);
        }
        return content;
    }

    static final class TooLarge extends RuntimeException {}

    /** These are sizes written by our own XLSX renderer, from its ZIP directory. */
    private static void checkWorkbookSize(byte[] content) {
        try (ZipFile archive = ZipFile.builder().setByteArray(content).get()) {
            long remaining = FilePurpose.MAX_XLSX_INFLATED_BYTES;
            var entries = archive.getEntries();
            while (entries.hasMoreElements()) {
                remaining -= entries.nextElement().getSize();
                if (remaining < 0) {
                    throw new TooLarge();
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("Could not read the report workbook's size", exception);
        }
    }

    /**
     * Text that starts with {@code =}, {@code +}, {@code -}, {@code @}, a tab or a carriage return
     * gets an apostrophe in front, so a spreadsheet shows it instead of running it. Numbers the
     * report itself produced are not text and are written as they are, negative ones included.
     */
    static String neutralise(String text) {
        if (text.isEmpty()) {
            return text;
        }
        char first = text.charAt(0);
        return first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r'
                ? "'" + text
                : text;
    }

    private static byte[] csv(List<List<Object>> rows) {
        // The byte-order mark makes spreadsheet programs read the file as UTF-8.
        StringBuilder out = new StringBuilder("\uFEFF");
        for (List<Object> row : rows) {
            for (int index = 0; index < row.size(); index++) {
                if (index > 0) {
                    out.append(',');
                }
                Object value = row.get(index);
                if (value instanceof Number number) {
                    out.append(number);
                } else if (value != null) {
                    out.append(quoted(neutralise(value.toString())));
                }
            }
            out.append("\r\n");
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String quoted(String text) {
        boolean needsQuotes = text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0
                || text.indexOf('\r') >= 0;
        return needsQuotes ? '"' + text.replace("\"", "\"\"") + '"' : text;
    }

    private static byte[] xlsx(List<List<Object>> rows) {
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(100); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            // Report files are capped at 50 MiB. Use standard ZIP entries so the private-file scanner can read them.
            workbook.setZip64Mode(Zip64Mode.Never);
            Sheet sheet = workbook.createSheet("Report");
            for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
                Row row = sheet.createRow(rowIndex);
                List<Object> values = rows.get(rowIndex);
                for (int index = 0; index < values.size(); index++) {
                    if (values.get(index) != null) {
                        write(row.createCell(index), values.get(index));
                    }
                }
            }
            workbook.write(out);
            return out.toByteArray();
        } catch (IOException exception) {
            throw new UncheckedIOException("Could not write a report workbook", exception);
        }
    }

    private static void write(Cell cell, Object value) {
        if (value instanceof Number number && exact(number)) {
            cell.setCellValue(number.doubleValue());
        } else {
            // Always a text cell, never a formula cell.
            cell.setCellValue(neutralise(value.toString()));
        }
    }

    /** A number too large for a spreadsheet to keep exactly is written as text. */
    private static boolean exact(Number number) {
        BigInteger whole = number instanceof BigInteger big ? big : BigInteger.valueOf(number.longValue());
        return whole.abs().compareTo(EXACT_LIMIT) <= 0;
    }
}
