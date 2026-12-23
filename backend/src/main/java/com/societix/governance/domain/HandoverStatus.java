package com.societix.governance.domain;

/** DRAFT -> TRANSFERRED -> ACKNOWLEDGED, or DRAFT -> CANCELLED. */
public enum HandoverStatus {
    /** The outgoing committee is preparing the pack; it still holds committee access. */
    DRAFT,
    /** Committee access and the planned bank signatories have moved to the incoming committee. */
    TRANSFERRED,
    /** At least one incoming committee member has acknowledged the pack. */
    ACKNOWLEDGED,
    /** The handover was abandoned before transfer; its incoming term is withdrawn. */
    CANCELLED
}
