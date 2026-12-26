package com.societix.platform.reports;

import java.util.List;

/**
 * The rows of a report, ready to be written as a file. A cell is a {@code String}, a whole
 * {@code Number}, a {@code java.time} value, a {@code Boolean} or null. Amounts are whole numbers
 * of paise.
 */
public record ReportTable(List<String> columns, List<List<Object>> rows) {

    public ReportTable {
        columns = List.copyOf(columns);
        rows = List.copyOf(rows);
    }
}
