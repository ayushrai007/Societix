package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.domain.PeriodStatus;
import com.societix.treasury.internal.AccountingPeriodService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Reads accounting periods of the request's verified society (SOC-13). */
@RestController
@Validated
@RequestMapping("/api/v1/accounting-periods")
@PreAuthorize("hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
        + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
        + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())")
public class AccountingPeriodController {

    private final AccountingPeriodService periods;

    public AccountingPeriodController(AccountingPeriodService periods) {
        this.periods = periods;
    }

    @GetMapping
    public AccountingPeriodPageResponse list(
            @RequestParam(required = false) @Min(2000) @Max(2999) Integer financialYear,
            @RequestParam(required = false) PeriodStatus status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate cursor,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        LocalDate yearStart = financialYear == null ? null : LocalDate.of(financialYear, 4, 1);
        return AccountingPeriodPageResponse.from(periods.list(
                RequestTenantContext.require(),
                new AccountingPeriodRepository.Filter(yearStart, status, from, to),
                cursor,
                limit));
    }

    @GetMapping("/{periodId}")
    public AccountingPeriodResponse get(@PathVariable long periodId) {
        return AccountingPeriodResponse.from(periods.get(RequestTenantContext.require(), periodId));
    }

    @GetMapping("/policy")
    public AccountingPeriodPolicyResponse policy() {
        return AccountingPeriodPolicyResponse.from(periods.policy(RequestTenantContext.require()));
    }
}
