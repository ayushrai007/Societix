package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.internal.FinancialStatementService;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Reads a society's statements; the society is always the request's verified society (SOC-13). */
@RestController
@RequestMapping("/api/v1/ledger")
public class FinancialStatementController {

    private static final String STATEMENT_READERS =
            "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
                    + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
                    + "T(com.societix.platform.identity.domain.Role).AUDITOR.name(), "
                    + "T(com.societix.platform.identity.domain.Role).ACCOUNTANT.name())";

    private final FinancialStatementService statements;

    public FinancialStatementController(FinancialStatementService statements) {
        this.statements = statements;
    }

    @GetMapping("/trial-balance")
    @PreAuthorize(STATEMENT_READERS)
    public TrialBalanceResponse trialBalance(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return TrialBalanceResponse.from(statements.trialBalance(RequestTenantContext.require(), from, to));
    }

    @GetMapping("/reports/pnl")
    @PreAuthorize(STATEMENT_READERS)
    public ProfitAndLossResponse profitAndLoss(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ProfitAndLossResponse.from(statements.profitAndLoss(RequestTenantContext.require(), from, to));
    }

    @GetMapping("/reports/balance-sheet")
    @PreAuthorize(STATEMENT_READERS)
    public BalanceSheetResponse balanceSheet(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return BalanceSheetResponse.from(statements.balanceSheet(RequestTenantContext.require(), from, to));
    }
}
