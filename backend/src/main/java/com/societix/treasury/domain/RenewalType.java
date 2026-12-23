package com.societix.treasury.domain;

/** How a vendor contract continues after its end date. */
public enum RenewalType {
    /** The contract ends on its end date. */
    NONE,
    /** The contract renews itself unless cancelled within the notice period. */
    AUTO_RENEW,
    /** The contract renews only if the society gives notice within the notice period. */
    RENEW_ON_NOTICE
}
