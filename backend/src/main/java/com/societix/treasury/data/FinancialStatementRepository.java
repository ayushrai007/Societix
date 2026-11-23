package com.societix.treasury.data;

import com.societix.treasury.domain.FinancialStatementCalculator.AccountActivity;
import com.societix.treasury.domain.FinancialStatementCalculator.AccountPeriodActivity;
import com.societix.treasury.domain.FinancialStatementCalculator.AccountType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Read-only ledger aggregation queries used to derive financial statements. */
@Repository
public class FinancialStatementRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public FinancialStatementRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<AccountActivity> findActivity(UUID tenantId, LocalDate from, LocalDate to) {
        return jdbc.query(
                """
                SELECT a.code, a.name, a.type,
                       COALESCE(SUM(e.debit_minor), 0) AS debit_minor,
                       COALESCE(SUM(e.credit_minor), 0) AS credit_minor
                FROM ledger_entry e
                JOIN ledger_transaction t
                  ON t.tenant_id = e.tenant_id AND t.id = e.txn_id
                JOIN ledger_account a
                  ON a.tenant_id = e.tenant_id AND a.id = e.account_id
                WHERE e.tenant_id = :tenantId
                  AND t.txn_date BETWEEN :fromDate AND :toDate
                GROUP BY a.code, a.name, a.type
                ORDER BY a.code
                """,
                parameters(tenantId, from, to),
                (result, row) -> new AccountActivity(
                        result.getString("code"),
                        result.getString("name"),
                        AccountType.valueOf(result.getString("type")),
                        integer(result.getBigDecimal("debit_minor")),
                        integer(result.getBigDecimal("credit_minor"))));
    }

    public List<AccountPeriodActivity> findActivityThrough(
            UUID tenantId, LocalDate from, LocalDate to) {
        return jdbc.query(
                """
                SELECT a.code, a.name, a.type,
                       COALESCE(SUM(e.debit_minor) FILTER (WHERE t.txn_date < :fromDate), 0)
                           AS opening_debit_minor,
                       COALESCE(SUM(e.credit_minor) FILTER (WHERE t.txn_date < :fromDate), 0)
                           AS opening_credit_minor,
                       COALESCE(SUM(e.debit_minor) FILTER (
                           WHERE t.txn_date BETWEEN :fromDate AND :toDate), 0)
                           AS movement_debit_minor,
                       COALESCE(SUM(e.credit_minor) FILTER (
                           WHERE t.txn_date BETWEEN :fromDate AND :toDate), 0)
                           AS movement_credit_minor
                FROM ledger_entry e
                JOIN ledger_transaction t
                  ON t.tenant_id = e.tenant_id AND t.id = e.txn_id
                JOIN ledger_account a
                  ON a.tenant_id = e.tenant_id AND a.id = e.account_id
                WHERE e.tenant_id = :tenantId
                  AND t.txn_date <= :toDate
                GROUP BY a.code, a.name, a.type
                ORDER BY a.code
                """,
                parameters(tenantId, from, to),
                (result, row) -> new AccountPeriodActivity(
                        result.getString("code"),
                        result.getString("name"),
                        AccountType.valueOf(result.getString("type")),
                        integer(result.getBigDecimal("opening_debit_minor")),
                        integer(result.getBigDecimal("opening_credit_minor")),
                        integer(result.getBigDecimal("movement_debit_minor")),
                        integer(result.getBigDecimal("movement_credit_minor"))));
    }

    private Map<String, ?> parameters(UUID tenantId, LocalDate from, LocalDate to) {
        return Map.of("tenantId", tenantId, "fromDate", from, "toDate", to);
    }

    private BigInteger integer(BigDecimal value) {
        return value.toBigIntegerExact();
    }
}
