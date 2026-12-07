package com.societix.treasury.api;

import com.societix.treasury.domain.FinancialStatementCalculator.ProfitAndLoss;
import com.societix.treasury.api.TrialBalanceResponse.AccountBalanceResponse;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;

public record ProfitAndLossResponse(
        String statement,
        LocalDate from,
        LocalDate to,
        List<AccountBalanceResponse> income,
        List<AccountBalanceResponse> expenses,
        BigInteger totalIncomeMinor,
        BigInteger totalExpensesMinor,
        BigInteger surplusMinor) {

    static ProfitAndLossResponse from(ProfitAndLoss statement) {
        return new ProfitAndLossResponse(
                "PROFIT_AND_LOSS",
                statement.from(),
                statement.to(),
                statement.income().stream().map(AccountBalanceResponse::from).toList(),
                statement.expenses().stream().map(AccountBalanceResponse::from).toList(),
                statement.totalIncomeMinor(),
                statement.totalExpensesMinor(),
                statement.surplusMinor());
    }
}
