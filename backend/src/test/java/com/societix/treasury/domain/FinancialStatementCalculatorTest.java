package com.societix.treasury.domain;

import static com.societix.treasury.domain.FinancialStatementCalculator.balanceSheet;
import static com.societix.treasury.domain.FinancialStatementCalculator.profitAndLoss;
import static com.societix.treasury.domain.FinancialStatementCalculator.trialBalance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.treasury.domain.FinancialStatementCalculator.AccountActivity;
import com.societix.treasury.domain.FinancialStatementCalculator.AccountPeriodActivity;
import com.societix.treasury.domain.FinancialStatementCalculator.AccountType;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class FinancialStatementCalculatorTest {

    private static final LocalDate FROM = LocalDate.of(2026, 2, 1);
    private static final LocalDate TO = LocalDate.of(2026, 2, 28);

    @Test
    void trialBalanceUsesNormalSidesAndRejectsUnbalancedAggregates() {
        var balanced = trialBalance(
                FROM,
                TO,
                List.of(
                        activity("1000", "Bank", AccountType.ASSET, 10_000, 2_500),
                        activity("4000", "Income", AccountType.INCOME, 0, 10_000),
                        activity("5000", "Expense", AccountType.EXPENSE, 2_500, 0)));

        assertThat(balanced.totalDebitMinor()).isEqualTo(amount(12_500));
        assertThat(balanced.totalCreditMinor()).isEqualTo(amount(12_500));
        assertThat(balanced.accounts())
                .extracting(account -> account.code() + ":" + account.balanceMinor())
                .containsExactly("1000:7500", "4000:10000", "5000:2500");

        assertThatThrownBy(() -> trialBalance(
                        FROM, TO, List.of(activity("1000", "Bank", AccountType.ASSET, 10_000, 0))))
                .isInstanceOf(FinancialStatementInvariantException.class)
                .hasMessageContaining("trial balance is not balanced");
    }

    @Test
    void profitAndLossSubtractsExpenseNormalBalancesFromIncomeNormalBalances() {
        var statement = profitAndLoss(
                FROM,
                TO,
                List.of(
                        activity("4000", "Maintenance Income", AccountType.INCOME, 500, 8_000),
                        activity("5000", "Security Expense", AccountType.EXPENSE, 2_000, 200),
                        activity("1000", "Bank", AccountType.ASSET, 7_500, 1_800)));

        assertThat(statement.totalIncomeMinor()).isEqualTo(amount(7_500));
        assertThat(statement.totalExpensesMinor()).isEqualTo(amount(1_800));
        assertThat(statement.surplusMinor()).isEqualTo(amount(5_700));
        assertThat(statement.income()).extracting(a -> a.code()).containsExactly("4000");
        assertThat(statement.expenses()).extracting(a -> a.code()).containsExactly("5000");
    }

    @Test
    void balanceSheetIncludesOpeningMovementAndProfitAndLossAsRetainedSurplus() {
        var statement = balanceSheet(
                FROM,
                TO,
                List.of(
                        periodActivity("1000", "Bank", AccountType.ASSET, 10_000, 0, 0, 2_500),
                        periodActivity("4000", "Income", AccountType.INCOME, 0, 10_000, 0, 0),
                        periodActivity("5000", "Expense", AccountType.EXPENSE, 0, 0, 2_500, 0)));

        assertThat(statement.assets()).singleElement().satisfies(bank -> {
            assertThat(bank.openingBalanceMinor()).isEqualTo(amount(10_000));
            assertThat(bank.movementMinor()).isEqualTo(amount(-2_500));
            assertThat(bank.closingBalanceMinor()).isEqualTo(amount(7_500));
        });
        assertThat(statement.equity())
                .filteredOn(line -> line.code().equals("RETAINED-SURPLUS"))
                .singleElement()
                .satisfies(retained -> {
                    assertThat(retained.openingBalanceMinor()).isEqualTo(amount(10_000));
                    assertThat(retained.movementMinor()).isEqualTo(amount(-2_500));
                    assertThat(retained.closingBalanceMinor()).isEqualTo(amount(7_500));
                });
        assertThat(statement.totalAssetsMinor()).isEqualTo(statement.totalLiabilitiesAndEquityMinor());
    }

    private AccountActivity activity(
            String code, String name, AccountType type, long debit, long credit) {
        return new AccountActivity(code, name, type, amount(debit), amount(credit));
    }

    private AccountPeriodActivity periodActivity(
            String code,
            String name,
            AccountType type,
            long openingDebit,
            long openingCredit,
            long movementDebit,
            long movementCredit) {
        return new AccountPeriodActivity(
                code,
                name,
                type,
                amount(openingDebit),
                amount(openingCredit),
                amount(movementDebit),
                amount(movementCredit));
    }

    private BigInteger amount(long value) {
        return BigInteger.valueOf(value);
    }
}
