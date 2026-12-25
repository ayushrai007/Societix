package com.societix.copilot.domain;

/**
 * The corpus kinds of the knowledge index (AI-05). Each kind names the record that owns it; only kinds
 * whose owning store exists today are indexed.
 */
public enum KnowledgeSourceKind {
    /** Societix-authored how-to articles, written by platform migrations; shared by every society. */
    HELP(true),
    /** Ledger summaries over transactions and entries (SOC-100); invoices follow in SOC-101. */
    LEDGER(true),
    /** Bylaws from the document repository; waits on SOC-165. */
    BYLAW(false),
    /** Society notices; waits on SOC-166. */
    NOTICE(false),
    /** Minutes of meetings; waits on SOC-168. */
    MOM(false),
    /** Vendor quotations; waits on SOC-115. */
    QUOTE(false);

    private final boolean indexed;

    KnowledgeSourceKind(boolean indexed) {
        this.indexed = indexed;
    }

    /** Whether sources of this kind can be indexed today. */
    public boolean indexed() {
        return indexed;
    }

    /** Whether sources of this kind belong to one society (every kind except {@link #HELP}). */
    public boolean societyOwned() {
        return this != HELP;
    }
}
