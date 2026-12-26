package com.societix.copilot.internal;

import com.societix.copilot.domain.QueryRefusal;
import com.societix.copilot.domain.QueryTemplate;
import com.societix.platform.identity.domain.TenantSql;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records every copilot query in {@code copilot_query_log}, in a transaction of its own, so a refusal
 * stays logged although the request then fails. Only the request's SHA-256 and length are kept: a
 * refused body may hold an injection attempt or a member's personal data. With a {@link Deadline} (a
 * copilot answer's), the row's statements are cut off by the server when it passes, lock waits included.
 */
@Component
class CopilotQueryLog {

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final StatementTimeout statementTimeout;

    CopilotQueryLog(JdbcTemplate jdbc, TenantSql tenantSql, StatementTimeout statementTimeout) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.statementTimeout = statementTimeout;
    }

    /**
     * Logs a query that answered; with a {@code deadline}, a row that cannot be written by then throws a
     * {@code DataAccessException} for which {@link StatementTimeout#isTimeout} is true, and is not written.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void answered(UUID tenant, UUID identity, QueryTemplate template, String body, int rows,
                         Deadline deadline) {
        insert(tenant, identity, template, "ANSWERED", null, body, rows, deadline);
    }

    /** Logs a refused query, bounded by {@code deadline} when one is given, as {@link #answered} is. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void refused(UUID tenant, UUID identity, QueryTemplate template, QueryRefusal refusal, String body,
                        Deadline deadline) {
        insert(tenant, identity, template, "REFUSED", refusal, body, null, deadline);
    }

    private void insert(UUID tenant, UUID identity, QueryTemplate template, String outcome,
                        QueryRefusal refusal, String body, Integer rows, Deadline deadline) {
        if (deadline != null) {
            statementTimeout.limit(deadline);
        }
        tenantSql.setTenant(tenant);
        String text = body == null ? "" : body;
        jdbc.update("""
                INSERT INTO copilot_query_log
                    (id, tenant_id, identity_id, template, outcome, refusal, request_sha256, request_length, row_count)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), tenant, identity, template == null ? null : template.name(), outcome,
                refusal == null ? null : refusal.name(), sha256(text), text.length(), rows);
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
