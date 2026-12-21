package com.societix.treasury.internal;

import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriod;
import java.time.LocalDate;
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
}
