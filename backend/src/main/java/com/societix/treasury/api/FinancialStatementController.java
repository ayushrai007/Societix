package com.societix.treasury.api;

import com.societix.platform.BadRequestException;
import com.societix.treasury.internal.FinancialStatementService;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ledger")
public class FinancialStatementController {

    private final FinancialStatementService statements;

    public FinancialStatementController(FinancialStatementService statements) {
        this.statements = statements;
    }

    @GetMapping("/trial-balance")
    public TrialBalanceResponse trialBalance(
            @RequestHeader("X-Tenant-Id") String tenant,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return TrialBalanceResponse.from(statements.trialBalance(tenantId(tenant), from, to));
    }

    @GetMapping("/reports/pnl")
    public ProfitAndLossResponse profitAndLoss(
            @RequestHeader("X-Tenant-Id") String tenant,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ProfitAndLossResponse.from(statements.profitAndLoss(tenantId(tenant), from, to));
    }

    @GetMapping("/reports/balance-sheet")
    public BalanceSheetResponse balanceSheet(
            @RequestHeader("X-Tenant-Id") String tenant,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return BalanceSheetResponse.from(statements.balanceSheet(tenantId(tenant), from, to));
    }

    private UUID tenantId(String tenant) {
        try {
            return UUID.fromString(tenant);
        } catch (IllegalArgumentException exception) {
            throw new BadRequestException(
                    "Invalid financial statement request",
                    "X-Tenant-Id must be a UUID",
                    "SOC-400-FINANCIAL-STATEMENT");
        }
    }
}
