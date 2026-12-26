package com.societix.platform.approval;

/** Where an approval round stands. Only {@code PENDING} accepts decisions. */
public enum ApprovalRoundStatus {
    PENDING,
    APPROVED,
    REJECTED,
    /** The subject changed, so a new round replaced this one. */
    SUPERSEDED,
    /** The subject was withdrawn or closed outside the engine, for example a cancelled payout. */
    CLOSED
}
