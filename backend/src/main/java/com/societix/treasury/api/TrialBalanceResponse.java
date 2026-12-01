package com.societix.treasury.api;

import com.societix.treasury.domain.FinancialStatementCalculator.AccountBalance;
import com.societix.treasury.domain.FinancialStatementCalculator.TrialBalance;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;

public record TrialBalanceResponse(
        String statement,
        LocalDate from,
        LocalDate to,
        List<AccountBalanceResponse> accounts,
        BigInteger totalDebitMinor,
        BigInteger totalCreditMinor,
        boolean balanced) {

    static TrialBalanceResponse from(TrialBalance statement) {
        return new TrialBalanceResponse(
                "TRIAL_BALANCE",
                statement.from(),
                statement.to(),
                statement.accounts().stream().map(AccountBalanceResponse::from).toList(),
                statement.totalDebitMinor(),
                statement.totalCreditMinor(),
                true);
    }

    public record AccountBalanceResponse(
            String code,
            String name,
            String type,
            BigInteger debitMinor,
            BigInteger creditMinor,
            BigInteger balanceMinor) {

        static AccountBalanceResponse from(AccountBalance account) {
            return new AccountBalanceResponse(
                    account.code(),
                    account.name(),
                    account.type().name(),
                    account.debitMinor(),
                    account.creditMinor(),
                    account.balanceMinor());
        }
    }
}
