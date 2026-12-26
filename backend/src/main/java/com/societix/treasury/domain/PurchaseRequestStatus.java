package com.societix.treasury.domain;

/** Where a purchase request is (SOC-115); purchase orders add later states in part 2. */
public enum PurchaseRequestStatus {
    DRAFT,
    SUBMITTED,
    APPROVED,
    CANCELLED
}
