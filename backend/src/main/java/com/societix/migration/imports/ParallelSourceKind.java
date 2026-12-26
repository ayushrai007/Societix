package com.societix.migration.imports;

/** What the treasurer uploads from the old system for a parallel-run comparison (SOC-203). */
public enum ParallelSourceKind {
    /** A Tally XML export, read like an import file. */
    TALLY_XML,
    /** A ledger sheet, CSV or .xlsx, read like an import file. */
    LEDGER_SHEET,
    /** The old system's trial balance for the compared range, CSV or .xlsx. */
    TRIAL_BALANCE
}
