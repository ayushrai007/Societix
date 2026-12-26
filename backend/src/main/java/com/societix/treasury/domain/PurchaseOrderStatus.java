package com.societix.treasury.domain;

/**
 * Where a purchase order is (SOC-115 part 2). {@code ISSUED}, {@code PART_RECEIVED} and {@code RECEIVED}
 * follow the quantities recorded in goods receipts; an amendment returns an issued order to {@code DRAFT}.
 */
public enum PurchaseOrderStatus {
    DRAFT,
    SUBMITTED,
    ISSUED,
    PART_RECEIVED,
    RECEIVED,
    CLOSED,
    CANCELLED;

    /** Approved and in force: goods can be received against it. */
    public boolean issued() {
        return this == ISSUED || this == PART_RECEIVED || this == RECEIVED;
    }
}
