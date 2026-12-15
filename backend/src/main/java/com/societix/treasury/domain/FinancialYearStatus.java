package com.societix.treasury.domain;

public enum FinancialYearStatus {
    OPEN,
    /** Permanent: no period of the year can be added, changed or reopened. */
    CLOSED
}
