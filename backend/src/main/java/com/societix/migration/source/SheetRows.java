package com.societix.migration.source;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/**
 * Rows of a CSV file or of an .xlsx workbook's first sheet, as text cells, for the sheet readers
 * ({@link LedgerSheetReader}, {@link TrialBalanceReader}). Rows are numbered as a spreadsheet shows them: a
 * quoted line break does not start a new row. For .xlsx, formulas are never evaluated (their cached values
 * are read), and POI's zip-bomb guards are tightened.
 */
final class SheetRows {

    static final long MAX_ZIP_ENTRY_BYTES = 200L * 1024 * 1024;
    static final long MAX_XLSX_TEXT_CHARS = 10L * 1024 * 1024;
    private static final int MAX_COLUMNS = 256;

    static {
        // POI's guards are JVM-wide. Tightened here; nothing else in Societix uses POI.
        ZipSecureFile.setMinInflateRatio(0.01);
        ZipSecureFile.setMaxEntrySize(MAX_ZIP_ENTRY_BYTES);
        ZipSecureFile.setMaxTextSize(MAX_XLSX_TEXT_CHARS);
    }

    private SheetRows() {
    }

    /** One sheet row; a {@code null} cell is an Excel error value such as {@code #REF!}. */
    record RawRow(int number, List<String> cells) {
    }

    /** Receives the rows in order. */
    interface Sink {

        /** Takes one row; false stops reading. */
        boolean accept(RawRow row);

        /** Reading stopped early: the file is incomplete. */
        void stop(String message);
    }

    static void readCsv(InputStream input, ReadLimits limits, Sink sink) {
        try (Reader text = new BufferedReader(TextInput.open(input, limits.maxBytes()))) {
            CsvRows rows = new CsvRows(text);
            List<String> cells;
            int number = 0;
            while ((cells = rows.next()) != null) {
                if (!sink.accept(new RawRow(++number, cells))) {
                    break;
                }
            }
        } catch (TextInput.TooLargeException tooLarge) {
            sink.stop("the file is larger than the " + limits.maxBytes() + "-byte limit");
        } catch (CharacterCodingException encoding) {
            sink.stop("the file is not valid UTF-8 or UTF-16 text");
        } catch (IOException unreadable) {
            sink.stop("the file could not be read");
        }
    }

    static void readXlsx(InputStream input, ReadLimits limits, Sink sink) {
        try (XSSFWorkbook workbook = new XSSFWorkbook(TextInput.limited(input, limits.maxBytes()))) {
            if (workbook.getNumberOfSheets() == 0) {
                sink.stop("the workbook has no sheets");
                return;
            }
            Sheet sheet = workbook.getSheetAt(0);
            for (Row row : sheet) {
                List<String> cells = new ArrayList<>();
                int width = Math.min(Math.max(row.getLastCellNum(), 0), MAX_COLUMNS);
                for (int i = 0; i < width; i++) {
                    cells.add(cellText(row.getCell(i)));
                }
                if (!sink.accept(new RawRow(row.getRowNum() + 1, cells))) {
                    break;
                }
            }
        } catch (TextInput.TooLargeException tooLarge) {
            sink.stop("the file is larger than the " + limits.maxBytes() + "-byte limit");
        } catch (IOException | RuntimeException unreadable) {
            boolean bomb = false;
            for (Throwable cause = unreadable; cause != null && !bomb; cause = cause.getCause()) {
                bomb = String.valueOf(cause.getMessage()).toLowerCase(Locale.ROOT).contains("zip bomb");
            }
            sink.stop(bomb
                    ? "the workbook expands far more than its size suggests (zip bomb guard), so it was not read"
                    : "the file is not a readable .xlsx workbook");
        }
    }

    /** Reads a cell without evaluating formulas: a formula cell gives its cached value. */
    private static String cellText(Cell cell) {
        if (cell == null) {
            return "";
        }
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        return switch (type) {
            case STRING -> cell.getStringCellValue();
            case NUMERIC -> DateUtil.isCellDateFormatted(cell)
                    ? cell.getLocalDateTimeCellValue().toLocalDate().toString()
                    : plain(cell.getNumericCellValue());
            case BOOLEAN -> Boolean.toString(cell.getBooleanCellValue());
            case ERROR -> null;
            default -> "";
        };
    }

    /** Excel shows 15 significant digits; floating noise beyond them is not part of the amount. */
    private static String plain(double value) {
        return new BigDecimal(Double.toString(value)).round(new MathContext(15)).stripTrailingZeros().toPlainString();
    }

    /** Minimal RFC 4180 reader: quoted fields may hold commas, doubled quotes and line breaks. */
    private static final class CsvRows {
        private final Reader in;
        private boolean done;

        CsvRows(Reader in) {
            this.in = in;
        }

        List<String> next() throws IOException {
            if (done) {
                return null;
            }
            List<String> cells = new ArrayList<>();
            StringBuilder cell = new StringBuilder();
            boolean quoted = false;
            boolean any = false;
            while (true) {
                int c = in.read();
                if (c < 0) {
                    done = true;
                    if (!any && cell.isEmpty() && cells.isEmpty()) {
                        return null;
                    }
                    cells.add(cell.toString());
                    return cells;
                }
                any = true;
                if (quoted) {
                    if (c == '"') {
                        in.mark(1);
                        int next = in.read();
                        if (next == '"') {
                            cell.append('"');
                        } else {
                            quoted = false;
                            if (next >= 0) {
                                in.reset();
                            }
                        }
                    } else {
                        cell.append((char) c);
                    }
                } else if (c == '"' && cell.isEmpty()) {
                    quoted = true;
                } else if (c == ',') {
                    cells.add(cell.toString());
                    cell.setLength(0);
                    if (cells.size() > MAX_COLUMNS) {
                        throw new IOException("too many columns");
                    }
                } else if (c == '\n') {
                    cells.add(cell.toString());
                    return cells;
                } else if (c != '\r') {
                    cell.append((char) c);
                }
            }
        }
    }
}
