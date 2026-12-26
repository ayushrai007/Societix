package com.societix.treasury.domain;

/** A goods receipt's standing (SOC-115 part 2); only {@code RECORDED} receipts count as received. */
public enum GoodsReceiptStatus {
    RECORDED,
    PENDING_APPROVAL,
    REJECTED,
    REVERSED
}
