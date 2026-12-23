package com.societix.treasury.domain;

/** SOC-113: a bill is recorded as a draft, approved (which books it), paid in parts, or cancelled. */
public enum VendorBillStatus {
    DRAFT,
    APPROVED,
    PART_PAID,
    PAID,
    CANCELLED;

    /** An approved bill that is not fully paid can take a payout. */
    public boolean payable() {
        return this == APPROVED || this == PART_PAID;
    }
}
