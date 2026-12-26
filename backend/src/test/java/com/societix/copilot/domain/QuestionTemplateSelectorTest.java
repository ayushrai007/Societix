package com.societix.copilot.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** SOC-181: the word rules that pick one safe query template and its typed parameters. */
class QuestionTemplateSelectorTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 26);

    @Test
    void aBalanceQuestionAsksForBalancesTodayAndKeepsOneNamedAccountType() {
        assertThat(select("What is our bank balance?"))
                .contains(choice(QueryTemplate.ACCOUNT_BALANCES_AS_OF, Map.of("asOf", "2026-12-26")));
        assertThat(select("Show the expense account balances as of 2026-09-30"))
                .contains(choice(QueryTemplate.ACCOUNT_BALANCES_AS_OF,
                        Map.of("asOf", "2026-09-30", "accountType", "EXPENSE")));
        assertThat(select("Asset and liability balances")).get()
                .satisfies(choice -> assertThat(choice.parameters()).doesNotContainKey("accountType"));
    }

    @Test
    void incomeOrExpenseQuestionsAskForMonthlyIncomeAndExpense() {
        assertThat(select("How much did we spend each month this financial year?"))
                .contains(choice(QueryTemplate.MONTHLY_INCOME_AND_EXPENSE,
                        Map.of("from", "2026-04-01", "to", "2026-12-26")));
        assertThat(select("What was our maintenance income last month?"))
                .contains(choice(QueryTemplate.MONTHLY_INCOME_AND_EXPENSE,
                        Map.of("from", "2026-11-01", "to", "2026-11-30")));
        assertThat(select("Expenses in FY 2025-26"))
                .contains(choice(QueryTemplate.MONTHLY_INCOME_AND_EXPENSE,
                        Map.of("from", "2025-04-01", "to", "2026-03-31")));
        assertThat(select("income in March 2026"))
                .contains(choice(QueryTemplate.MONTHLY_INCOME_AND_EXPENSE,
                        Map.of("from", "2026-03-01", "to", "2026-03-31")));
        assertThat(select("expenditure during the last financial year"))
                .contains(choice(QueryTemplate.MONTHLY_INCOME_AND_EXPENSE,
                        Map.of("from", "2025-04-01", "to", "2026-03-31")));
    }

    @Test
    void accountTotalsNeedATotalsWordAndAnAccountWordAndTakeExplicitDatesInOrder() {
        assertThat(select("Debit and credit totals for each account from 2026-02-28 to 2026-01-01"))
                .contains(choice(QueryTemplate.ACCOUNT_TOTALS, Map.of("from", "2026-01-01", "to", "2026-02-28")));
        assertThat(select("Ledger totals since 2026-10-01"))
                .contains(choice(QueryTemplate.ACCOUNT_TOTALS, Map.of("from", "2026-10-01", "to", "2026-12-26")));
    }

    @Test
    void howToQuestionsAndNoiseSelectNothing() {
        assertThat(select("How do I approve a new member?")).isEmpty();
        assertThat(select("Who is the secretary?")).isEmpty();
        assertThat(select("")).isEmpty();
        assertThat(QuestionTemplateSelector.select(null, TODAY)).isEmpty();
    }

    @Test
    void injectedTextNeverReachesAParameter() {
        Optional<QuestionTemplateSelector.Choice> choice =
                select("balance as of 2026-02-30'; DROP TABLE ledger_entry; --");
        assertThat(choice).get().satisfies(found -> {
            assertThat(found.template()).isEqualTo(QueryTemplate.ACCOUNT_BALANCES_AS_OF);
            assertThat(found.parameters().get("asOf")).isEqualTo("2026-12-26");
            assertThat(found.parameters()).doesNotContainKey("accountType");
            found.parameters().forEach((name, value) -> assertThat(value).matches("[0-9A-Z-]+"));
        });
    }

    @Test
    void everyChoiceParsesUnderItsTemplatesOwnParameterTypes() {
        for (String question : new String[] {"bank balance", "monthly income", "account totals 2026-27",
                "expense balances on 2027-01-31", "income for sept 2026"}) {
            QuestionTemplateSelector.Choice choice = select(question).orElseThrow();
            for (QueryParameter parameter : choice.template().parameters()) {
                String value = choice.parameters().get(parameter.name());
                if (value != null || parameter.required()) {
                    assertThat(parameter.parse(value)).as(question + " " + parameter.name()).isNotNull();
                }
            }
        }
    }

    @Test
    void theFinancialYearStartsOnTheFirstOfApril() {
        assertThat(QuestionTemplateSelector.financialYearStart(LocalDate.of(2027, 3, 31)))
                .isEqualTo(LocalDate.of(2026, 4, 1));
        assertThat(QuestionTemplateSelector.financialYearStart(LocalDate.of(2026, 4, 1)))
                .isEqualTo(LocalDate.of(2026, 4, 1));
    }

    private static Optional<QuestionTemplateSelector.Choice> select(String question) {
        return QuestionTemplateSelector.select(question, TODAY);
    }

    private static QuestionTemplateSelector.Choice choice(QueryTemplate template, Map<String, String> parameters) {
        return new QuestionTemplateSelector.Choice(template, parameters);
    }
}
