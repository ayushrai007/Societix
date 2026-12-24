package com.societix.treasury.internal;

import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriod;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

final class AccountingPeriodRules {

    private AccountingPeriodRules() {}

    /**
     * The first financial year that has no periods, which is the earliest a mode change can apply to.
     * Empty while the latest period ends before 31 March, because its year is only partly covered.
     */
    static Optional<LocalDate> firstYearWithoutPeriods(Optional<AccountingPeriod> latest, LocalDate today) {
        if (latest.isEmpty()) {
            return Optional.of(AccountingCalendar.financialYearStart(today));
        }
        LocalDate next = latest.get().endsOn().plusDays(1);
        return next.equals(AccountingCalendar.financialYearStart(next)) ? Optional.of(next) : Optional.empty();
    }

    /** PostgreSQL keeps microseconds, so a replayed response is identical to the first one. */
    static Instant now(Clock clock) {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static String requireKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 200) {
            throw new AccountingPeriodRequestException("Idempotency-Key must contain between 1 and 200 characters");
        }
        return idempotencyKey.trim();
    }
}
