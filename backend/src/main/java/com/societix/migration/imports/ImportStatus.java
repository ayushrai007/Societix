package com.societix.migration.imports;

/**
 * An import job's state. This part uses {@code PREVIEWED} and {@code COMMITTED}; the commit runs in one
 * request and one transaction, so {@code COMMITTING}, {@code FAILED} and {@code CANCELLED} are reserved
 * for the asynchronous commit and the cancel command of a later part.
 */
public enum ImportStatus {
    PREVIEWED,
    COMMITTING,
    COMMITTED,
    FAILED,
    CANCELLED
}
