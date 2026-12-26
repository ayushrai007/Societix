package com.societix.migration.source;

import com.societix.migration.source.SheetRows.RawRow;
import java.io.InputStream;
import java.math.BigDecimal;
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

/**
 * Reads a simple ledger sheet, as CSV or .xlsx, with the columns {@code Date}, {@code Voucher Type},
 * {@code Voucher No}, {@code Ledger}, {@code Debit}, {@code Credit} and optionally {@code Narration}.
 * Headers are matched case-insensitively. Nothing is saved.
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

    private enum Column {
        DATE("date"), TYPE("voucher type"), NUMBER("voucher no", "voucher no.", "voucher number"),
        LEDGER("ledger"), DEBIT("debit"), CREDIT("credit"), NARRATION("narration");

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

    public SourceReadResult readCsv(InputStream input) {
        Assembler assembler = new Assembler(limits);
        SheetRows.readCsv(input, limits, assembler);
        return assembler.finish();
    }

    public SourceReadResult readXlsx(InputStream input) {
        Assembler assembler = new Assembler(limits);
        SheetRows.readXlsx(input, limits, assembler);
        return assembler.finish();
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

    private static final class Assembler implements SheetRows.Sink {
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

        @Override
        public void stop(String message) {
            complete = false;
            errors.add("file", message);
        }

        @Override
        public boolean accept(RawRow row) {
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
                if (column != Column.NARRATION && !found.containsKey(column)) {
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
            line(row, location).ifPresentOrElse(current.lines::add, () -> current.bad = true);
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
            SourceVoucher read = new SourceVoucher(voucher.key, voucher.type, voucher.number, voucher.date,
                    voucher.narration.isEmpty() ? null : voucher.narration.toString(), false, voucher.lines);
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
