package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.BadRequestException;
import com.societix.treasury.internal.FinancialStatementService;
import com.societix.treasury.internal.LedgerReportService;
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
                    + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())";

    private final FinancialStatementService statements;
    private final LedgerReportService reports;

    public FinancialStatementController(FinancialStatementService statements, LedgerReportService reports) {
        this.statements = statements;
        this.reports = reports;
    }

    /**
     * {@code from} and {@code to} give the period trial balance; {@code financialYear} (such as
     * {@code 2026-27}) gives the fiscal-year trial balance with opening and closing per account (SOC-110).
     */
    @GetMapping("/trial-balance")
    @PreAuthorize(STATEMENT_READERS)
    public Object trialBalance(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String financialYear) {
        if (financialYear != null) {
            if (from != null || to != null) {
                throw new BadRequestException("Invalid financial statement request",
                        "Give either financialYear or from and to, not both", "FINANCIAL-STATEMENT");
            }
            return reports.yearTrialBalance(RequestTenantContext.require(), financialYear);
        }
        if (from == null || to == null) {
            throw new BadRequestException("Invalid financial statement request",
                    "from and to, or financialYear, are required", "FINANCIAL-STATEMENT");
        }
        return TrialBalanceResponse.from(statements.trialBalance(RequestTenantContext.require(), from, to));
    }

    @GetMapping("/reports/pnl")
    @PreAuthorize(STATEMENT_READERS)
    public ProfitAndLossResponse profitAndLoss(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        java.util.UUID society = RequestTenantContext.require();
        return ProfitAndLossResponse.from(statements.profitAndLoss(society, from, to),
                statements.profitAndLoss(society, from.minusYears(1), to.minusYears(1)));
    }

    @GetMapping("/reports/balance-sheet")
    @PreAuthorize(STATEMENT_READERS)
    public BalanceSheetResponse balanceSheet(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        java.util.UUID society = RequestTenantContext.require();
        return BalanceSheetResponse.from(statements.balanceSheet(society, from, to),
                statements.balanceSheet(society, from.minusYears(1), to.minusYears(1)));
    }
}
