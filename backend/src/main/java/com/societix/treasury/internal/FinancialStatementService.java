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
import org.springframework.transaction.annotation.Isolation;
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

    /** A statement for a period and the same period a year earlier, read from one snapshot. */
    public record Comparative<T>(T current, T previousYear) {}

    /**
     * The profit and loss for the period and the same period a year earlier (SOC-110). Both are read in
     * one repeatable-read transaction, so a journal posted while the report is built is in both or
     * neither.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Comparative<ProfitAndLoss> comparativeProfitAndLoss(UUID tenantId, LocalDate from, LocalDate to) {
        return new Comparative<>(
                profitAndLoss(tenantId, from, to), profitAndLoss(tenantId, from.minusYears(1), to.minusYears(1)));
    }

    /**
     * The balance sheet for the period and the same period a year earlier (SOC-110), on one snapshot, so
     * a prior-dated journal posted meanwhile can't be in last year's figures and missing from this year's
     * cumulative balances.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Comparative<BalanceSheet> comparativeBalanceSheet(UUID tenantId, LocalDate from, LocalDate to) {
        return new Comparative<>(
                balanceSheet(tenantId, from, to), balanceSheet(tenantId, from.minusYears(1), to.minusYears(1)));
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
                "FINANCIAL-STATEMENT");
    }
}
