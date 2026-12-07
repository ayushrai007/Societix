package com.societix.treasury.internal;

import com.societix.platform.BadRequestException;
import com.societix.treasury.data.FinancialStatementRepository;
import com.societix.treasury.domain.FinancialStatementCalculator;
import com.societix.treasury.domain.FinancialStatementCalculator.BalanceSheet;
import com.societix.treasury.domain.FinancialStatementCalculator.ProfitAndLoss;
import com.societix.treasury.domain.FinancialStatementCalculator.TrialBalance;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Establishes the RLS tenant context and derives read-only reports from ledger entries. */
@Service
public class FinancialStatementService {

    private final JdbcTemplate jdbc;
    private final FinancialStatementRepository repository;

    public FinancialStatementService(JdbcTemplate jdbc, FinancialStatementRepository repository) {
        this.jdbc = jdbc;
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public TrialBalance trialBalance(UUID tenantId, LocalDate from, LocalDate to) {
        validate(from, to);
        setTenant(tenantId);
        return FinancialStatementCalculator.trialBalance(
                from, to, repository.findActivity(tenantId, from, to));
    }

    @Transactional(readOnly = true)
    public ProfitAndLoss profitAndLoss(UUID tenantId, LocalDate from, LocalDate to) {
        validate(from, to);
        setTenant(tenantId);
        return FinancialStatementCalculator.profitAndLoss(
                from, to, repository.findActivity(tenantId, from, to));
    }

    @Transactional(readOnly = true)
    public BalanceSheet balanceSheet(UUID tenantId, LocalDate from, LocalDate to) {
        validate(from, to);
        setTenant(tenantId);
        return FinancialStatementCalculator.balanceSheet(
                from, to, repository.findActivityThrough(tenantId, from, to));
    }

    private void setTenant(UUID tenantId) {
        jdbc.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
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
