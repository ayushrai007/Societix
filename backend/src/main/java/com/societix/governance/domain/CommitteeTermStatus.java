package com.societix.governance.domain;

/** PROPOSED -> ACTIVE -> ENDED, or PROPOSED -> WITHDRAWN when its handover is cancelled. */
public enum CommitteeTermStatus {
    PROPOSED,
    ACTIVE,
    ENDED,
    WITHDRAWN
}
