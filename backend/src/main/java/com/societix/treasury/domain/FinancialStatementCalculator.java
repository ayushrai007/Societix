package com.societix.treasury.domain;

import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Pure accounting calculations over ledger aggregates. */
public final class FinancialStatementCalculator {

    private static final BigInteger ZERO = BigInteger.ZERO;
    private static final String RETAINED_SURPLUS_CODE = "RETAINED-SURPLUS";

    private FinancialStatementCalculator() {}

    public static TrialBalance trialBalance(
            LocalDate from, LocalDate to, List<AccountActivity> activities) {
        List<AccountBalance> accounts = activities.stream()
                .map(activity -> new AccountBalance(
                        activity.code(),
                        activity.name(),
                        activity.type(),
                        activity.debitMinor(),
                        activity.creditMinor(),
                        normalBalance(activity.type(), activity.debitMinor(), activity.creditMinor())))
                .toList();
        BigInteger totalDebit = sum(accounts, AccountBalance::debitMinor);
        BigInteger totalCredit = sum(accounts, AccountBalance::creditMinor);
        requireBalanced(totalDebit, totalCredit, "trial balance");
        return new TrialBalance(from, to, accounts, totalDebit, totalCredit);
    }

    public static ProfitAndLoss profitAndLoss(
            LocalDate from, LocalDate to, List<AccountActivity> activities) {
        List<AccountBalance> income = balancesOfType(activities, AccountType.INCOME);
        List<AccountBalance> expenses = balancesOfType(activities, AccountType.EXPENSE);
        BigInteger totalIncome = sum(income, AccountBalance::balanceMinor);
        BigInteger totalExpenses = sum(expenses, AccountBalance::balanceMinor);
        return new ProfitAndLoss(
                from, to, income, expenses, totalIncome, totalExpenses, totalIncome.subtract(totalExpenses));
    }

    public static BalanceSheet balanceSheet(
            LocalDate from, LocalDate to, List<AccountPeriodActivity> activities) {
        List<BalanceSheetLine> assets = new ArrayList<>();
        List<BalanceSheetLine> liabilities = new ArrayList<>();
        List<BalanceSheetLine> equity = new ArrayList<>();

        BigInteger openingIncome = ZERO;
        BigInteger movementIncome = ZERO;
        BigInteger openingExpenses = ZERO;
        BigInteger movementExpenses = ZERO;

        for (AccountPeriodActivity activity : activities) {
            BigInteger opening = normalBalance(
                    activity.type(), activity.openingDebitMinor(), activity.openingCreditMinor());
            BigInteger movement = normalBalance(
                    activity.type(), activity.movementDebitMinor(), activity.movementCreditMinor());
            switch (activity.type()) {
                case ASSET -> assets.add(line(activity, opening, movement));
                case LIABILITY -> liabilities.add(line(activity, opening, movement));
                case EQUITY -> equity.add(line(activity, opening, movement));
                case INCOME -> {
                    openingIncome = openingIncome.add(opening);
                    movementIncome = movementIncome.add(movement);
                }
                case EXPENSE -> {
                    openingExpenses = openingExpenses.add(opening);
                    movementExpenses = movementExpenses.add(movement);
                }
            }
        }

        BigInteger openingRetainedSurplus = openingIncome.subtract(openingExpenses);
        BigInteger movementRetainedSurplus = movementIncome.subtract(movementExpenses);
        equity.add(new BalanceSheetLine(
                RETAINED_SURPLUS_CODE,
                "Retained surplus / (deficit)",
                AccountType.EQUITY,
                openingRetainedSurplus,
                movementRetainedSurplus,
                openingRetainedSurplus.add(movementRetainedSurplus)));

        BigInteger totalAssets = sum(assets, BalanceSheetLine::closingBalanceMinor);
        BigInteger totalLiabilities = sum(liabilities, BalanceSheetLine::closingBalanceMinor);
        BigInteger totalEquity = sum(equity, BalanceSheetLine::closingBalanceMinor);
        BigInteger liabilitiesAndEquity = totalLiabilities.add(totalEquity);
        requireBalanced(totalAssets, liabilitiesAndEquity, "balance sheet");

        return new BalanceSheet(
                from,
                to,
                List.copyOf(assets),
                List.copyOf(liabilities),
                List.copyOf(equity),
                totalAssets,
                totalLiabilities,
                totalEquity,
                liabilitiesAndEquity);
    }

    private static List<AccountBalance> balancesOfType(
            List<AccountActivity> activities, AccountType type) {
        return activities.stream()
                .filter(activity -> activity.type() == type)
                .map(activity -> new AccountBalance(
                        activity.code(),
                        activity.name(),
                        activity.type(),
                        activity.debitMinor(),
                        activity.creditMinor(),
                        normalBalance(activity.type(), activity.debitMinor(), activity.creditMinor())))
                .toList();
    }

    private static BalanceSheetLine line(
            AccountPeriodActivity activity, BigInteger opening, BigInteger movement) {
        return new BalanceSheetLine(
                activity.code(),
                activity.name(),
                activity.type(),
                opening,
                movement,
                opening.add(movement));
    }

    private static BigInteger normalBalance(
            AccountType type, BigInteger debitMinor, BigInteger creditMinor) {
        return type.debitNormal
                ? debitMinor.subtract(creditMinor)
                : creditMinor.subtract(debitMinor);
    }

    private static <T> BigInteger sum(List<T> values, Amount<T> amount) {
        return values.stream().map(amount::get).reduce(ZERO, BigInteger::add);
    }

    private static void requireBalanced(BigInteger left, BigInteger right, String statement) {
        if (!left.equals(right)) {
            throw new FinancialStatementInvariantException(
                    statement + " is not balanced: " + left + " != " + right);
        }
    }

    @FunctionalInterface
    private interface Amount<T> {
        BigInteger get(T value);
    }

    public enum AccountType {
        ASSET(true),
        LIABILITY(false),
        EQUITY(false),
        INCOME(false),
        EXPENSE(true);

        private final boolean debitNormal;

        AccountType(boolean debitNormal) {
            this.debitNormal = debitNormal;
        }
    }

    public record AccountActivity(
            String code,
            String name,
            AccountType type,
            BigInteger debitMinor,
            BigInteger creditMinor) {

        public AccountActivity {
            Objects.requireNonNull(code);
            Objects.requireNonNull(name);
            Objects.requireNonNull(type);
            Objects.requireNonNull(debitMinor);
            Objects.requireNonNull(creditMinor);
        }
    }

    public record AccountPeriodActivity(
            String code,
            String name,
            AccountType type,
            BigInteger openingDebitMinor,
            BigInteger openingCreditMinor,
            BigInteger movementDebitMinor,
            BigInteger movementCreditMinor) {}

    public record AccountBalance(
            String code,
            String name,
            AccountType type,
            BigInteger debitMinor,
            BigInteger creditMinor,
            BigInteger balanceMinor) {}

    public record TrialBalance(
            LocalDate from,
            LocalDate to,
            List<AccountBalance> accounts,
            BigInteger totalDebitMinor,
            BigInteger totalCreditMinor) {}

    public record ProfitAndLoss(
            LocalDate from,
            LocalDate to,
            List<AccountBalance> income,
            List<AccountBalance> expenses,
            BigInteger totalIncomeMinor,
            BigInteger totalExpensesMinor,
            BigInteger surplusMinor) {}

    public record BalanceSheetLine(
            String code,
            String name,
            AccountType type,
            BigInteger openingBalanceMinor,
            BigInteger movementMinor,
            BigInteger closingBalanceMinor) {}

    public record BalanceSheet(
            LocalDate from,
            LocalDate to,
            List<BalanceSheetLine> assets,
            List<BalanceSheetLine> liabilities,
            List<BalanceSheetLine> equity,
            BigInteger totalAssetsMinor,
            BigInteger totalLiabilitiesMinor,
            BigInteger totalEquityMinor,
            BigInteger totalLiabilitiesAndEquityMinor) {}
}
