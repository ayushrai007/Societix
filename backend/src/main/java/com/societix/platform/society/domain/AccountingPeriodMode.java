package com.societix.platform.society.domain;

import org.springframework.modulith.NamedInterface;

/** How a society's accounting periods are defined. A financial year runs from 1 April to 31 March. */
@NamedInterface("accounting-period-mode")
public enum AccountingPeriodMode {
    /** One period per calendar month. The default. */
    MONTHLY,
    /** One period per financial year. */
    ANNUAL,
    /** The society defines its own contiguous date ranges. */
    MANUAL
}
