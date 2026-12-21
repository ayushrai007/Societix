package com.societix.treasury.domain;

/** The maker-checker requests that can be raised today. Reopen and year close arrive with part 2B. */
public enum PeriodRequestKind {
    MODE_CHANGE,
    MANUAL_CREATE,
    MANUAL_EDIT
}
