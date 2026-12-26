package com.societix.copilot.domain;

import com.societix.platform.identity.domain.Role;
import java.util.List;
import java.util.Set;

/**
 * The fixed queries the copilot may run (SOC-182). The copilot picks a template and gives its
 * parameters; it never supplies SQL. Every template is one SELECT over the {@code copilot_view_}
 * views, with {@code ?} placeholders bound in {@link #parameters()} order after the society.
 *
 * <p>Each template answers from a report in docs/api/reports.md and keeps that report's roles. All
 * three are society totals with no personal data, so none needs the caller's unit scope (SOC-19);
 * a template that returns one unit's figures must add that scope before it is listed here.
 */
public enum QueryTemplate {

    ACCOUNT_TOTALS(
            "Debit and credit totals for each ledger account between two dates",
            List.of(QueryParameter.date("from"), QueryParameter.date("to")),
            List.of("accountCode", "accountName", "accountType", "debitMinor", "creditMinor"),
            """
            SELECT account_code, account_name, account_type,
                   SUM(debit_minor) AS debit_minor, SUM(credit_minor) AS credit_minor
            FROM copilot_view_ledger_activity
            WHERE tenant_id = ? AND txn_date BETWEEN ? AND ?
            GROUP BY account_code, account_name, account_type
            ORDER BY account_code
            """),

    MONTHLY_INCOME_AND_EXPENSE(
            "Income and expenditure for each month between two dates",
            List.of(QueryParameter.date("from"), QueryParameter.date("to")),
            List.of("month", "incomeMinor", "expenseMinor"),
            """
            SELECT to_char(date_trunc('month', txn_date), 'YYYY-MM') AS month,
                   COALESCE(SUM(credit_minor - debit_minor) FILTER (WHERE account_type = 'INCOME'), 0)
                       AS income_minor,
                   COALESCE(SUM(debit_minor - credit_minor) FILTER (WHERE account_type = 'EXPENSE'), 0)
                       AS expense_minor
            FROM copilot_view_ledger_activity
            WHERE tenant_id = ? AND txn_date BETWEEN ? AND ?
              AND account_type IN ('INCOME', 'EXPENSE')
            GROUP BY 1
            ORDER BY 1
            """),

    ACCOUNT_BALANCES_AS_OF(
            "The balance of each ledger account at the end of a date, optionally of one account type",
            List.of(QueryParameter.date("asOf"),
                    QueryParameter.optionalChoice("accountType",
                            List.of("ASSET", "LIABILITY", "EQUITY", "INCOME", "EXPENSE"))),
            List.of("accountCode", "accountName", "accountType", "isFund", "balanceMinor"),
            """
            SELECT account_code, account_name, account_type, is_fund,
                   SUM(CASE WHEN account_type IN ('ASSET', 'EXPENSE') THEN debit_minor - credit_minor
                            ELSE credit_minor - debit_minor END) AS balance_minor
            FROM copilot_view_ledger_activity
            WHERE tenant_id = ? AND txn_date <= ?
              AND (CAST(? AS text) IS NULL OR account_type = CAST(? AS text))
            GROUP BY account_code, account_name, account_type, is_fund
            ORDER BY account_code
            """);

    /** The roles of the statements these templates answer from (docs/api/reports.md). */
    private static final Set<Role> STATEMENT_READERS = Set.of(Role.TREASURER, Role.SECRETARY, Role.AUDITOR);

    private final String description;
    private final List<QueryParameter> parameters;
    private final List<String> columns;
    private final String sql;

    QueryTemplate(String description, List<QueryParameter> parameters, List<String> columns, String sql) {
        this.description = description;
        this.parameters = parameters;
        this.columns = columns;
        this.sql = sql;
    }

    public String description() {
        return description;
    }

    public List<QueryParameter> parameters() {
        return parameters;
    }

    public List<String> columns() {
        return columns;
    }

    public String sql() {
        return sql;
    }

    public Set<Role> roles() {
        return STATEMENT_READERS;
    }

    public boolean allows(Set<Role> callerRoles) {
        return callerRoles.stream().anyMatch(roles()::contains);
    }

    /** The template with this exact name, or null. */
    public static QueryTemplate named(String name) {
        for (QueryTemplate template : values()) {
            if (template.name().equals(name)) {
                return template;
            }
        }
        return null;
    }
}
