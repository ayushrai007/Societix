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
 * refused body may hold an injection attempt or a member's personal data.
 */
@Component
class CopilotQueryLog {

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;

    CopilotQueryLog(JdbcTemplate jdbc, TenantSql tenantSql) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void answered(UUID tenant, UUID identity, QueryTemplate template, String body, int rows) {
        insert(tenant, identity, template, "ANSWERED", null, body, rows);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void refused(UUID tenant, UUID identity, QueryTemplate template, QueryRefusal refusal, String body) {
        insert(tenant, identity, template, "REFUSED", refusal, body, null);
    }

    private void insert(UUID tenant, UUID identity, QueryTemplate template, String outcome,
                        QueryRefusal refusal, String body, Integer rows) {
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
