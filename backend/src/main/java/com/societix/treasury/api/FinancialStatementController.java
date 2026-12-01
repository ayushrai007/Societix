package com.societix.treasury.api;

import com.societix.treasury.internal.FinancialStatementService;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ledger")
public class FinancialStatementController {

    private static final String STATEMENT_READERS =
            "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
                    + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
                    + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())";

    private final FinancialStatementService statements;

    public FinancialStatementController(FinancialStatementService statements) {
        this.statements = statements;
    }

    @GetMapping("/trial-balance")
    @PreAuthorize(STATEMENT_READERS)
    public TrialBalanceResponse trialBalance(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return TrialBalanceResponse.from(statements.trialBalance(tenantId(jwt), from, to));
    }

    @GetMapping("/reports/pnl")
    @PreAuthorize(STATEMENT_READERS)
    public ProfitAndLossResponse profitAndLoss(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ProfitAndLossResponse.from(statements.profitAndLoss(tenantId(jwt), from, to));
    }

    @GetMapping("/reports/balance-sheet")
    @PreAuthorize(STATEMENT_READERS)
    public BalanceSheetResponse balanceSheet(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return BalanceSheetResponse.from(statements.balanceSheet(tenantId(jwt), from, to));
    }

    private UUID tenantId(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("tenantId"));
    }
}
