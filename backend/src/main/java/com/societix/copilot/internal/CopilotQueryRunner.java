package com.societix.copilot.internal;

import com.societix.copilot.domain.QueryTemplate;
import com.societix.platform.identity.domain.TenantSql;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Runs one {@link QueryTemplate} in a new read-only transaction. It refuses to run unless PostgreSQL
 * reports the transaction as read-only, so even a template written by mistake can't change data.
 */
@Component
class CopilotQueryRunner {

    static final int MAX_ROWS = 500;

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final StatementTimeout statementTimeout;

    CopilotQueryRunner(JdbcTemplate jdbc, TenantSql tenantSql, StatementTimeout statementTimeout) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.statementTimeout = statementTimeout;
    }

    record Result(List<Map<String, Object>> rows, boolean truncated) {}

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Result run(UUID tenant, QueryTemplate template, List<Object> arguments) {
        return run(tenant, template, arguments, null);
    }

    /**
     * Runs the template; with a {@code deadline}, the template's statement runs with
     * {@code statement_timeout} set to what is left of it, so the server cancels it when it passes.
     */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Result run(UUID tenant, QueryTemplate template, List<Object> arguments, Deadline deadline) {
        requireReadOnly();
        tenantSql.setTenant(tenant);
        if (deadline != null) {
            statementTimeout.limit(deadline);
        }
        List<Object> bound = new ArrayList<>();
        bound.add(tenant);
        bound.addAll(arguments);
        List<Map<String, Object>> rows = jdbc.query(
                template.sql() + " LIMIT " + (MAX_ROWS + 1), (result, index) -> row(template, result), bound.toArray());
        boolean truncated = rows.size() > MAX_ROWS;
        return new Result(truncated ? List.copyOf(rows.subList(0, MAX_ROWS)) : rows, truncated);
    }

    /** Fails closed when the transaction can write, for example when a caller's transaction was joined. */
    void requireReadOnly() {
        String readOnly = jdbc.queryForObject("SELECT current_setting('transaction_read_only')", String.class);
        if (!"on".equals(readOnly)) {
            throw new IllegalStateException("Copilot queries run only in a read-only transaction");
        }
    }

    private static Map<String, Object> row(QueryTemplate template, ResultSet result) throws SQLException {
        ResultSetMetaData meta = result.getMetaData();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int column = 1; column <= meta.getColumnCount(); column++) {
            Object value = result.getObject(column);
            row.put(template.columns().get(column - 1),
                    value instanceof BigDecimal decimal ? decimal.toBigIntegerExact() : value);
        }
        return row;
    }
}
