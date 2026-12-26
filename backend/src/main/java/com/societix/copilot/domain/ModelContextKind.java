package com.societix.copilot.domain;

/**
 * Where a context chunk sent to a model came from. The names match the corpus kinds of AI-05, so the data
 * residency guard ({@code societix.copilot.models.allowed-context-kinds}) can be set in the same words.
 */
public enum ModelContextKind {
    /** Societix-authored help articles; no tenant data. */
    HELP,
    /** Ledger, invoice and payment data of one society. */
    LEDGER,
    /** A society's bylaws. */
    BYLAW,
    /** A society's notices. */
    NOTICE,
    /** Minutes of a society's meetings. */
    MOM,
    /** Vendor quotations received by a society. */
    QUOTE
}
