package com.societix.treasury.api;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import com.societix.treasury.domain.PeriodChange;
import com.societix.treasury.domain.PeriodRequestKind;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Month;

/** {@code kind} decides which of the other fields are required; see {@code docs/api/accounting-periods.md}. */
public record RaiseAccountingPeriodRequest(
        @NotNull PeriodRequestKind kind,
        AccountingPeriodMode mode,
        BigDecimal periodId,
        LocalDate startsOn,
        LocalDate endsOn,
        @Min(2000) @Max(2999) Integer financialYear,
        @Size(max = 500) String reason) {

    PeriodChange toChange() {
        LocalDate yearStart = financialYear == null ? null : LocalDate.of(financialYear, Month.APRIL, 1);
        return new PeriodChange(kind, mode, exactPeriodId(), startsOn, endsOn, yearStart);
    }

    /** Binding to {@code Long} would silently cut 12.9 down to period 12. */
    private Long exactPeriodId() {
        try {
            return periodId == null ? null : periodId.longValueExact();
        } catch (ArithmeticException exception) {
            throw new AccountingPeriodRequestException("periodId must be a whole number");
        }
    }
}
