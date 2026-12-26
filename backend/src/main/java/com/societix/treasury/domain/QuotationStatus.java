package com.societix.treasury.domain;

/** A quotation's standing in its request's comparison; at most one is {@code SELECTED}. */
public enum QuotationStatus {
    RECEIVED,
    SHORTLISTED,
    SELECTED,
    REJECTED
}
