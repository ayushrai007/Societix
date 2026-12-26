package com.societix.treasury.data;

import com.societix.treasury.funds.FundBalances;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Fund balances read from the posted ledger with {@code ledger_fund_balance} (V68), all in one statement so
 * they share one snapshot and one time.
 */
@Repository
public class FundBalanceRepository {

    private final JdbcTemplate jdbc;

    public FundBalanceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public FundBalances.Snapshot activeByCode(UUID tenantId, String[] codes) {
        return read("""
                SELECT a.id, a.code, a.name, ledger_fund_balance(a.tenant_id, a.id) AS balance_minor,
                       statement_timestamp() AS as_of
                FROM ledger_account a
                WHERE a.tenant_id = ? AND a.is_fund AND a.active AND a.code = ANY (?)
                ORDER BY a.code
                """, tenantId, codes, "text");
    }

    public FundBalances.Snapshot byId(UUID tenantId, Long[] ids) {
        return read("""
                SELECT a.id, a.code, a.name, ledger_fund_balance(a.tenant_id, a.id) AS balance_minor,
                       statement_timestamp() AS as_of
                FROM ledger_account a
                WHERE a.tenant_id = ? AND a.is_fund AND a.id = ANY (?)
                ORDER BY a.code
                """, tenantId, ids, "bigint");
    }

    private FundBalances.Snapshot read(String sql, UUID tenantId, Object[] keys, String keyType) {
        List<FundBalances.Fund> funds = new ArrayList<>();
        Instant[] asOf = {null};
        jdbc.query(sql, statement -> {
            statement.setObject(1, tenantId);
            statement.setArray(2, statement.getConnection().createArrayOf(keyType, keys));
        }, result -> {
            funds.add(new FundBalances.Fund(result.getLong("id"), result.getString("code"), result.getString("name"),
                    result.getLong("balance_minor")));
            asOf[0] = result.getTimestamp("as_of").toInstant();
        });
        if (asOf[0] == null) {
            asOf[0] = jdbc.queryForObject("SELECT statement_timestamp()", Timestamp.class).toInstant();
        }
        return new FundBalances.Snapshot(asOf[0], funds);
    }
}
