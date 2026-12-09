package com.societix.treasury.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.FinancialStatementRepository;
import com.societix.treasury.domain.FinancialStatementCalculator;
import com.societix.treasury.domain.FinancialStatementCalculator.BalanceSheet;
import com.societix.treasury.domain.FinancialStatementCalculator.ProfitAndLoss;
import com.societix.treasury.domain.FinancialStatementCalculator.TrialBalance;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Derives read-only reports from ledger entries of the request's verified society.
 *
 * <p>The request's transaction already carries that society as {@code app.tenant_id} (SOC-13);
 * {@link TenantSql#setTenant(UUID)} only confirms it and refuses any other society.
 */
@Service
public class FinancialStatementService {

    private final TenantSql tenantSql;
    private final FinancialStatementRepository repository;

    public FinancialStatementService(TenantSql tenantSql, FinancialStatementRepository repository) {
        this.tenantSql = tenantSql;
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public TrialBalance trialBalance(UUID tenantId, LocalDate from, LocalDate to) {
        validate(from, to);
        tenantSql.setTenant(tenantId);
        return FinancialStatementCalculator.trialBalance(
                from, to, repository.findActivity(tenantId, from, to));
    }

    @Transactional(readOnly = true)
    public ProfitAndLoss profitAndLoss(UUID tenantId, LocalDate from, LocalDate to) {
        validate(from, to);
        tenantSql.setTenant(tenantId);
        return FinancialStatementCalculator.profitAndLoss(
                from, to, repository.findActivity(tenantId, from, to));
    }

    @Transactional(readOnly = true)
    public BalanceSheet balanceSheet(UUID tenantId, LocalDate from, LocalDate to) {
        validate(from, to);
        tenantSql.setTenant(tenantId);
        return FinancialStatementCalculator.balanceSheet(
                from, to, repository.findActivityThrough(tenantId, from, to));
    }

    private void validate(LocalDate from, LocalDate to) {
        if (from.isAfter(to)) {
            throw invalidRequest("Report start date must be on or before end date");
        }
    }

    private BadRequestException invalidRequest(String detail) {
        return new BadRequestException(
                "Invalid financial statement request",
                detail,
                "SOC-400-FINANCIAL-STATEMENT");
    }
}
