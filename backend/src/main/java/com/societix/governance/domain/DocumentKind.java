package com.societix.governance.domain;

/** What a society document is (SOC-165). The kind is fixed when the document is created. */
public enum DocumentKind {
    BYLAW,
    REGISTRATION,
    AUDIT_REPORT,
    MINUTES,
    CONTRACT,
    POLICY;

    /** Whether each version must say when it takes effect; other kinds default to the society's today. */
    public boolean requiresEffectiveFrom() {
        return this == BYLAW;
    }
}
