package com.societix.migration.source;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.CharacterCodingException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/**
 * Reads a simple ledger sheet, as CSV or .xlsx, with the columns {@code Date}, {@code Voucher Type},
 * {@code Voucher No}, {@code Ledger}, {@code Debit}, {@code Credit} and optionally {@code Narration} and
 * {@code Year End Closing}. Headers are matched case-insensitively. Nothing is saved.
 *
 * <p>A voucher is a year-end closing entry ({@link YearEndClosing}) when a row of it says {@code Yes} (also
 * {@code Y}, {@code True} or {@code 1}) in the {@code Year End Closing} column, and is not one when a row
 * says {@code No} ({@code N}, {@code False}, {@code 0}). The rows of one voucher must not disagree. Where
 * every row leaves the column blank, or the sheet has no such column, the voucher type decides: one of
 * {@link YearEndClosing#VOUCHER_TYPES} is a closing entry.
 *
 * <p>Rows are numbered as a spreadsheet shows them: a quoted line break does not start a new row.
 *
 * <p>Consecutive rows with the same voucher type, number and date form one voucher. A row whose date,
 * type and number are all blank continues the voucher above it. Dates are day-first (Indian
 * convention): {@code 2024-04-01}, {@code 01-04-2024}, {@code 01/04/2024}, {@code 01-Apr-2024} or
 * {@code 1-Apr-24}. A sheet has no voucher identifier, so the source key is derived from voucher
 * type, number and date, which do not change between exports; the voucher number is therefore
 * required.
 *
 * <p>For .xlsx, only the first sheet is read, formulas are never evaluated (their cached values are
 * read), and POI's zip-bomb guards are tightened.
 */
public final class LedgerSheetReader {

    static final long MAX_ZIP_ENTRY_BYTES = 200L * 1024 * 1024;
    static final long MAX_XLSX_TEXT_CHARS = 10L * 1024 * 1024;
    private static final int MAX_COLUMNS = 256;

    static {
        // POI's guards are JVM-wide. Tightened here; nothing else in Societix uses POI.
        ZipSecureFile.setMinInflateRatio(0.01);
        ZipSecureFile.setMaxEntrySize(MAX_ZIP_ENTRY_BYTES);
        ZipSecureFile.setMaxTextSize(MAX_XLSX_TEXT_CHARS);
    }

    private enum Column {
        DATE("date"), TYPE("voucher type"), NUMBER("voucher no", "voucher no.", "voucher number"),
        LEDGER("ledger"), DEBIT("debit"), CREDIT("credit"), NARRATION("narration"),
        YEAR_END_CLOSING("year end closing", "year-end closing", "closing entry");

        private final List<String> headers;

        Column(String... headers) {
            this.headers = List.of(headers);
        }
    }

    private static final List<DateTimeFormatter> DATES = List.of(
            DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("d-M-uuuu").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("d/M/uuuu").withResolverStyle(ResolverStyle.STRICT),
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d-MMM-uuuu")
                    .toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT),
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d-MMM-")
                    .appendValueReduced(java.time.temporal.ChronoField.YEAR, 2, 2, 2000)
                    .toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT));

    private final ReadLimits limits;

    public LedgerSheetReader() {
        this(ReadLimits.DEFAULT);
    }

    public LedgerSheetReader(ReadLimits limits) {
        this.limits = limits;
    }

    /** One sheet row; a {@code null} cell is an Excel error value such as {@code #REF!}. */
    private record RawRow(int number, List<String> cells) {
    }

    public SourceReadResult readCsv(InputStream input) {
        Assembler assembler = new Assembler(limits);
        try (Reader text = new BufferedReader(TextInput.open(input, limits.maxBytes()))) {
            CsvRows rows = new CsvRows(text);
            List<String> cells;
            int number = 0;
            while ((cells = rows.next()) != null) {
                if (!assembler.accept(new RawRow(++number, cells))) {
                    break;
                }
            }
        } catch (TextInput.TooLargeException tooLarge) {
            assembler.stop("the file is larger than the " + limits.maxBytes() + "-byte limit");
        } catch (CharacterCodingException encoding) {
            assembler.stop("the file is not valid UTF-8 or UTF-16 text");
        } catch (IOException unreadable) {
            assembler.stop("the file could not be read");
        }
        return assembler.finish();
    }

    public SourceReadResult readXlsx(InputStream input) {
        Assembler assembler = new Assembler(limits);
        try (XSSFWorkbook workbook = new XSSFWorkbook(TextInput.limited(input, limits.maxBytes()))) {
            if (workbook.getNumberOfSheets() == 0) {
                assembler.stop("the workbook has no sheets");
                return assembler.finish();
            }
            Sheet sheet = workbook.getSheetAt(0);
            for (Row row : sheet) {
                List<String> cells = new ArrayList<>();
                int width = Math.min(Math.max(row.getLastCellNum(), 0), MAX_COLUMNS);
                for (int i = 0; i < width; i++) {
                    cells.add(cellText(row.getCell(i)));
                }
                if (!assembler.accept(new RawRow(row.getRowNum() + 1, cells))) {
                    break;
                }
            }
        } catch (TextInput.TooLargeException tooLarge) {
            assembler.stop("the file is larger than the " + limits.maxBytes() + "-byte limit");
        } catch (IOException | RuntimeException unreadable) {
            boolean bomb = false;
            for (Throwable cause = unreadable; cause != null && !bomb; cause = cause.getCause()) {
                bomb = String.valueOf(cause.getMessage()).toLowerCase(Locale.ROOT).contains("zip bomb");
            }
            assembler.stop(bomb
                    ? "the workbook expands far more than its size suggests (zip bomb guard), so it was not read"
                    : "the file is not a readable .xlsx workbook");
        }
        return assembler.finish();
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

    private static final class VoucherInProgress {
        final String key;
        final String type;
        final String number;
        final LocalDate date;
        final int firstRow;
        int lastRow;
        final StringBuilder narration = new StringBuilder();
        final List<SourceVoucherLine> lines = new ArrayList<>();
        boolean bad;
        /** The Year End Closing column's answer: null until a row of the voucher gives one. */
        Boolean closingMark;

        VoucherInProgress(String key, String type, String number, LocalDate date, int row) {
            this.key = key;
            this.type = type;
            this.number = number;
            this.date = date;
            this.firstRow = row;
            this.lastRow = row;
        }

        String location() {
            return (firstRow == lastRow ? "row " + firstRow : "rows " + firstRow + "-" + lastRow)
                    + (number == null ? "" : ", voucher number " + number);
        }
    }

    private static final class Assembler {
        private final ReadLimits limits;
        private final ErrorList errors;
        private final List<SourceVoucher> vouchers = new ArrayList<>();
        private final Set<String> keys = new HashSet<>();
        private Map<Column, Integer> columns;
        private VoucherInProgress current;
        private long rows;
        private boolean complete = true;

        Assembler(ReadLimits limits) {
            this.limits = limits;
            this.errors = new ErrorList(limits.maxErrors());
        }

        void stop(String message) {
            complete = false;
            errors.add("file", message);
        }

        boolean accept(RawRow row) {
            if (++rows > limits.maxElements()) {
                stop("the sheet has more than " + limits.maxElements() + " rows");
                return false;
            }
            if (row.cells().stream().allMatch(c -> c != null && c.isBlank())) {
                return true;
            }
            if (columns == null) {
                return header(row);
            }
            dataRow(row);
            return true;
        }

        private boolean header(RawRow row) {
            Map<Column, Integer> found = new java.util.EnumMap<>(Column.class);
            for (int i = 0; i < row.cells().size(); i++) {
                String cell = row.cells().get(i);
                if (cell == null) {
                    continue;
                }
                String normalised = cell.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
                for (Column column : Column.values()) {
                    if (column.headers.contains(normalised) && !found.containsKey(column)) {
                        found.put(column, i);
                    }
                }
            }
            List<String> missing = new ArrayList<>();
            for (Column column : Column.values()) {
                if (column != Column.NARRATION && column != Column.YEAR_END_CLOSING && !found.containsKey(column)) {
                    missing.add(column.headers.getFirst());
                }
            }
            if (!missing.isEmpty()) {
                complete = false;
                errors.add("row " + row.number(), "the header row is missing the columns: " + String.join(", ", missing));
                return false;
            }
            columns = found;
            return true;
        }

        private String cell(RawRow row, Column column) {
            Integer index = columns.get(column);
            if (index == null || index >= row.cells().size()) {
                return "";
            }
            String value = row.cells().get(index);
            return value == null ? null : value.strip();
        }

        private void dataRow(RawRow row) {
            String location = "row " + row.number();
            for (Column column : columns.keySet()) {
                if (cell(row, column) == null) {
                    errors.add(location, "the " + column.headers.getFirst() + " cell holds an Excel error value");
                    if (current != null) {
                        current.bad = true;
                    }
                    return;
                }
            }
            String rawDate = cell(row, Column.DATE);
            String type = cell(row, Column.TYPE);
            String number = cell(row, Column.NUMBER);
            boolean continuation = rawDate.isEmpty() && type.isEmpty() && number.isEmpty();
            if (continuation) {
                if (current == null) {
                    errors.add(location, "a row without Date, Voucher Type and Voucher No must follow a voucher row");
                    return;
                }
            } else {
                LocalDate date = parseDate(rawDate);
                String key = date == null || type.isEmpty() || number.isEmpty()
                        ? null : "sheet:" + type + "|" + number + "|" + date;
                if (current == null || key == null || !key.equals(current.key)) {
                    flush();
                    current = new VoucherInProgress(key, emptyToNull(type), emptyToNull(number), date, row.number());
                    if (date == null) {
                        errors.add(location, "Date is missing or not a date such as 2024-04-01 or 01-04-2024");
                        current.bad = true;
                    }
                    if (type.isEmpty()) {
                        errors.add(location, "Voucher Type is missing");
                        current.bad = true;
                    }
                    if (number.isEmpty()) {
                        errors.add(location, "Voucher No is missing; it is needed for a stable source key");
                        current.bad = true;
                    }
                }
            }
            current.lastRow = row.number();
            String narration = cell(row, Column.NARRATION);
            if (!narration.isEmpty()) {
                if (!current.narration.isEmpty()) {
                    current.narration.append('\n');
                }
                current.narration.append(narration);
            }
            closingMark(cell(row, Column.YEAR_END_CLOSING), location);
            line(row, location).ifPresentOrElse(current.lines::add, () -> current.bad = true);
        }

        private void closingMark(String text, String location) {
            if (text.isEmpty()) {
                return;
            }
            Boolean mark = switch (text.toLowerCase(Locale.ROOT)) {
                case "yes", "y", "true", "1" -> Boolean.TRUE;
                case "no", "n", "false", "0" -> Boolean.FALSE;
                default -> null;
            };
            if (mark == null) {
                errors.add(location, "Year End Closing must be Yes or No");
                current.bad = true;
            } else if (current.closingMark != null && !current.closingMark.equals(mark)) {
                errors.add(location, "the rows of one voucher disagree on Year End Closing");
                current.bad = true;
            } else {
                current.closingMark = mark;
            }
        }

        private Optional<SourceVoucherLine> line(RawRow row, String location) {
            String ledger = cell(row, Column.LEDGER);
            if (ledger.isEmpty()) {
                errors.add(location, "Ledger is missing");
                return Optional.empty();
            }
            Optional<Long> debit = amount(cell(row, Column.DEBIT), location, "Debit");
            Optional<Long> credit = amount(cell(row, Column.CREDIT), location, "Credit");
            if (debit.isEmpty() || credit.isEmpty()) {
                return Optional.empty();
            }
            if (debit.get() != 0 && credit.get() != 0) {
                errors.add(location, "a row may have a Debit or a Credit, not both");
                return Optional.empty();
            }
            if (debit.get() == 0 && credit.get() == 0) {
                errors.add(location, "the row has neither a Debit nor a Credit");
                return Optional.empty();
            }
            return Optional.of(new SourceVoucherLine(ledger, debit.get(), credit.get()));
        }

        private Optional<Long> amount(String text, String location, String column) {
            if (text.isEmpty()) {
                return Optional.of(0L);
            }
            Optional<Long> minor = MinorUnits.parseGrouped(text);
            if (minor.isEmpty()) {
                errors.add(location, column + " is not a number with at most 2 decimals");
                return Optional.empty();
            }
            if (minor.get() < 0) {
                errors.add(location, column + " is negative; put the amount in the other column instead");
                return Optional.empty();
            }
            return minor;
        }

        private void flush() {
            VoucherInProgress voucher = current;
            current = null;
            if (voucher == null || voucher.bad) {
                return;
            }
            // The column, where a row fills it in, decides; otherwise the voucher type does.
            boolean closing = voucher.closingMark != null
                    ? voucher.closingMark : YearEndClosing.isClosingType(voucher.type);
            SourceVoucher read = new SourceVoucher(voucher.key, voucher.type, voucher.number, voucher.date,
                    voucher.narration.isEmpty() ? null : voucher.narration.toString(), false, voucher.lines, closing);
            if (read.totalDebitMinor() != read.totalCreditMinor()) {
                errors.add(voucher.location(), "debits and credits do not balance: debits "
                        + BigDecimal.valueOf(read.totalDebitMinor(), 2).toPlainString() + ", credits "
                        + BigDecimal.valueOf(read.totalCreditMinor(), 2).toPlainString());
                return;
            }
            if (!keys.add(voucher.key)) {
                errors.add(voucher.location(), "this voucher type, number and date appear in more than one place"
                        + " in the file");
                return;
            }
            vouchers.add(read);
        }

        SourceReadResult finish() {
            if (complete) {
                flush();
                if (columns == null) {
                    stop("the file has no header row");
                }
            }
            return new SourceReadResult(List.of(), List.of(), vouchers, errors.toList(), complete);
        }

        private static LocalDate parseDate(String text) {
            if (text.isEmpty()) {
                return null;
            }
            for (DateTimeFormatter format : DATES) {
                try {
                    return LocalDate.parse(text, format);
                } catch (DateTimeParseException tryNext) {
                    // next format
                }
            }
            return null;
        }

        private static String emptyToNull(String text) {
            return text.isEmpty() ? null : text;
        }
    }
}
