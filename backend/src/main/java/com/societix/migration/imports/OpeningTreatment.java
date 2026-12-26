package com.societix.migration.imports;

/**
 * What a commit does with the file's opening balances (SOC-200, decided 2026-12-26). In a preview it is
 * what the commit would do now.
 */
public enum OpeningTreatment {
    /** The earliest file of the society's history: its opening balances are one balanced journal. */
    POSTED,
    /**
     * A later file: the society already has a committed import, so its opening balances are compared with
     * the ledger's balances before its opening date, not posted. Any difference blocks the commit.
     */
    COMPARED,
    /** Nothing to post or compare: no opening balances, or a ledger sheet, which states none. */
    NONE
}
