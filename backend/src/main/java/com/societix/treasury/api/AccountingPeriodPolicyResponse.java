package com.societix.treasury.api;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.domain.AccountingPeriodPolicy;
import java.time.LocalDate;

public record AccountingPeriodPolicyResponse(
        LocalDate financialYearStart,
        AccountingPeriodMode mode,
        LocalDate nextChangeFrom,
        AccountingPeriodMode nextMode) {

    static AccountingPeriodPolicyResponse from(AccountingPeriodPolicy policy) {
        return new AccountingPeriodPolicyResponse(
                policy.financialYearStart(), policy.mode(), policy.nextChangeFrom(), policy.nextMode());
    }
}
