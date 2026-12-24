package com.societix.treasury.domain;

/** The {@code entry_kind} of a ledger transaction. An adjustment also needs an adjustment reason. */
public enum EntryKind {
    ORDINARY,
    ADJUSTMENT
}
