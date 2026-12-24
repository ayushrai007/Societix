package com.societix.treasury.domain;

import java.time.LocalDate;

/**
 * Where a posting goes. Use {@code postingDate} as {@code txn_date}. When {@link #redirected()} is
 * true, record {@code valueDate} in the journal's description or source reference.
 */
public record PostingPeriod(long periodId, LocalDate postingDate, LocalDate valueDate) {

    public boolean redirected() {
        return !postingDate.equals(valueDate);
    }
}
