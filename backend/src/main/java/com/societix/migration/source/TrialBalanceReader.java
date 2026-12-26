package com.societix.migration.source;

import com.societix.migration.source.SheetRows.RawRow;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads an old system's trial balance for one date range, as CSV or .xlsx (first sheet), for the parallel
 * run (SOC-203). Columns, matched case-insensitively: {@code Ledger} (or {@code Particulars}),
 * {@code Opening Balance}, {@code Debit}, {@code Credit} and {@code Closing Balance}. Nothing is saved.
 *
 * <p>A balance is a number with {@code Dr} or {@code Cr} after it ({@code 1,500.00 Dr}), or a signed number
 * where negative is a credit; a blank cell is zero. Debits and credits are non-negative. Every row must
 * add up (closing = opening + debits - credits), a ledger may appear only once, and the whole trial balance
 * must balance (openings sum to zero, debits equal credits, so closings sum to zero too). A row whose ledger is {@code Total} or
 * {@code Grand Total} is the totals row: it is checked against the sum of the rows, never counted as a
 * ledger. Like the other readers, errors name the row, never a field's value.
 */
public final class TrialBalanceReader {

    /** One ledger of the trial balance, in paise, debit positive. */
    public record Row(String ledgerName, long openingMinor, long debitMinor, long creditMinor, long closingMinor) {}

    /**
     * Everything read from one trial balance.
     *
     * @param complete false when reading stopped before the end of the file
     */
    public record Result(List<Row> rows, List<ReadError> errors, boolean complete) {

        public Result {
            rows = List.copyOf(rows);
            errors = List.copyOf(errors);
        }

        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    private enum Column {
        LEDGER("ledger", "particulars", "ledger name"),
        OPENING("opening balance", "opening"),
        DEBIT("debit", "debits"),
        CREDIT("credit", "credits"),
        CLOSING("closing balance", "closing");

        private final List<String> headers;

        Column(String... headers) {
            this.headers = List.of(headers);
        }
    }

    private static final Pattern SIDED = Pattern.compile("(?i)^(.*?)\\s*(dr|cr)\\.?$");
    private static final Set<String> TOTALS = Set.of("total", "grand total");

    private final ReadLimits limits;

    public TrialBalanceReader() {
        this(ReadLimits.DEFAULT);
    }

    public TrialBalanceReader(ReadLimits limits) {
        this.limits = limits;
    }

    public Result readCsv(InputStream input) {
        Assembler assembler = new Assembler(limits);
        SheetRows.readCsv(input, limits, assembler);
        return assembler.finish();
    }

    public Result readXlsx(InputStream input) {
        Assembler assembler = new Assembler(limits);
        SheetRows.readXlsx(input, limits, assembler);
        return assembler.finish();
    }

    private static final class Assembler implements SheetRows.Sink {
        private final ReadLimits limits;
        private final ErrorList errors;
        private final List<Row> rows = new ArrayList<>();
        private final Set<String> names = new HashSet<>();
        private Map<Column, Integer> columns;
        private long read;
        private boolean complete = true;
        private boolean anyBad;
        private Row totals;
        private int totalsRow;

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
            if (++read > limits.maxElements()) {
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
            Map<Column, Integer> found = new EnumMap<>(Column.class);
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
                if (!found.containsKey(column)) {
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
            int index = columns.get(column);
            if (index >= row.cells().size()) {
                return "";
            }
            String value = row.cells().get(index);
            return value == null ? null : value.strip();
        }

        private void dataRow(RawRow row) {
            String location = "row " + row.number();
            for (Column column : Column.values()) {
                if (cell(row, column) == null) {
                    errors.add(location, "the " + column.headers.getFirst() + " cell holds an Excel error value");
                    anyBad = true;
                    return;
                }
            }
            String ledger = cell(row, Column.LEDGER);
            if (ledger.isEmpty()) {
                errors.add(location, "Ledger is missing");
                anyBad = true;
                return;
            }
            Optional<Long> opening = balance(cell(row, Column.OPENING), location, "Opening Balance");
            Optional<Long> debit = amount(cell(row, Column.DEBIT), location, "Debit");
            Optional<Long> credit = amount(cell(row, Column.CREDIT), location, "Credit");
            Optional<Long> closing = balance(cell(row, Column.CLOSING), location, "Closing Balance");
            if (opening.isEmpty() || debit.isEmpty() || credit.isEmpty() || closing.isEmpty()) {
                anyBad = true;
                return;
            }
            Row read = new Row(ledger, opening.get(), debit.get(), credit.get(), closing.get());
            if (TOTALS.contains(ledger.toLowerCase(Locale.ROOT))) {
                if (totals != null) {
                    errors.add(location, "the trial balance has more than one totals row");
                    anyBad = true;
                    return;
                }
                totals = read;
                totalsRow = row.number();
                return;
            }
            try {
                if (Math.subtractExact(Math.addExact(read.openingMinor(), read.debitMinor()), read.creditMinor())
                        != read.closingMinor()) {
                    errors.add(location, "the closing balance is not the opening balance plus debits less credits");
                    anyBad = true;
                    return;
                }
            } catch (ArithmeticException tooLarge) {
                errors.add(location, "the amounts are too large");
                anyBad = true;
                return;
            }
            if (!names.add(ledger)) {
                errors.add(location, "this ledger appears in more than one row");
                anyBad = true;
                return;
            }
            rows.add(read);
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

        /** A balance, debit positive: {@code 1,500.00 Dr}, {@code 1,500.00 Cr}, or signed with negative a credit. */
        private Optional<Long> balance(String text, String location, String column) {
            if (text.isEmpty()) {
                return Optional.of(0L);
            }
            Matcher sided = SIDED.matcher(text);
            if (sided.matches()) {
                Optional<Long> minor = MinorUnits.parseGrouped(sided.group(1));
                if (minor.isEmpty() || minor.get() < 0) {
                    errors.add(location, column + " is not an amount with at most 2 decimals and Dr or Cr");
                    return Optional.empty();
                }
                return Optional.of(sided.group(2).equalsIgnoreCase("dr") ? minor.get() : -minor.get());
            }
            Optional<Long> minor = MinorUnits.parseGrouped(text);
            if (minor.isEmpty()) {
                errors.add(location, column + " is not a number with at most 2 decimals, or one followed by Dr or Cr");
            }
            return minor;
        }

        Result finish() {
            if (complete && columns == null) {
                stop("the file has no header row");
            }
            if (complete && !anyBad) {
                long opening = 0;
                long debit = 0;
                long credit = 0;
                try {
                    for (Row row : rows) {
                        opening = Math.addExact(opening, row.openingMinor());
                        debit = Math.addExact(debit, row.debitMinor());
                        credit = Math.addExact(credit, row.creditMinor());
                    }
                    if (opening != 0) {
                        errors.add("file", "the opening balances do not balance");
                    }
                    if (debit != credit) {
                        errors.add("file", "the debits do not equal the credits");
                    }
                    if (totals != null && (totals.debitMinor() != debit || totals.creditMinor() != credit)) {
                        errors.add("row " + totalsRow, "the totals row is not the sum of the ledger rows");
                    }
                } catch (ArithmeticException tooLarge) {
                    errors.add("file", "the totals are too large");
                }
            }
            return new Result(rows, errors.toList(), complete);
        }
    }
}
