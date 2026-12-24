package com.societix.treasury.domain;

/** The maker-checker requests a treasurer can raise. A secretary may decide any of them. */
public enum PeriodRequestKind {
    MODE_CHANGE(false),
    MANUAL_CREATE(false),
    MANUAL_EDIT(false),
    REOPEN(true),
    FINANCIAL_YEAR_CLOSE(true);

    private final boolean auditorMayDecide;

    PeriodRequestKind(boolean auditorMayDecide) {
        this.auditorMayDecide = auditorMayDecide;
    }

    public boolean auditorMayDecide() {
        return auditorMayDecide;
    }
}
