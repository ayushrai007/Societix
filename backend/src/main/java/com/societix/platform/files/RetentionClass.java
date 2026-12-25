package com.societix.platform.files;

import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;

/**
 * How long an attached file is kept before the retention job deletes it.
 *
 * <p>The periods are Societix defaults (decided 2026-12-23) and still need counsel's confirmation.
 */
public enum RetentionClass {
    /** Generated output that can be produced again, such as a report export. */
    TRANSIENT(Period.ofDays(7)),
    /** Day-to-day records, such as ticket photos and move documents. */
    OPERATIONAL(Period.ofYears(1)),
    /** Books-of-account support, such as bills, receipt proofs and contracts. */
    FINANCIAL(Period.ofYears(8)),
    /** Society documents such as bylaws: kept until their owner removes them. */
    PERMANENT(null);

    private final Period period;

    RetentionClass(Period period) {
        this.period = period;
    }

    /** When a file attached at {@code from} is deleted, or null when it is kept. */
    public Instant deleteAfter(Instant from) {
        return period == null ? null : from.atOffset(ZoneOffset.UTC).plus(period).toInstant();
    }
}
