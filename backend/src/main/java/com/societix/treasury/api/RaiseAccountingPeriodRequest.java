package com.societix.treasury.api;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.domain.PeriodRequestKind;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/** {@code kind} decides which of the other fields are required; see {@code docs/api/accounting-periods.md}. */
public record RaiseAccountingPeriodRequest(
        @NotNull PeriodRequestKind kind,
        AccountingPeriodMode mode,
        Long periodId,
        LocalDate startsOn,
        LocalDate endsOn,
        @Min(2000) @Max(2999) Integer financialYear,
        @Size(max = 500) String reason) {}
