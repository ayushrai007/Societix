package com.societix.migration.imports;

/** What an import job reads. Both kinds are financial, so their commit needs a second reviewer. */
public enum ImportKind {
    /** A Tally XML export: masters (groups, ledgers with opening balances) and vouchers. */
    TALLY_XML("IMPORT_TALLY"),
    /** A ledger sheet, CSV or .xlsx, one voucher line per row. It carries no opening balances. */
    LEDGER_SHEET("IMPORT_SHEET");

    private final String sourceType;

    ImportKind(String sourceType) {
        this.sourceType = sourceType;
    }

    /** The {@code source_type} of the ledger transactions this kind posts. */
    public String sourceType() {
        return sourceType;
    }
}
