package com.societix.treasury.domain;

/** Who initiates a posting, which decides what happens when its own date does not accept it. */
public enum PostingSource {
    /** A person asked for this posting and can react to a {@code 409}. */
    USER,
    /** An event consumer, such as invoices or settlements, that must not lose the posting. */
    AUTOMATED
}
