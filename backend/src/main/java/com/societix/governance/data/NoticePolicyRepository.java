package com.societix.governance.data;

import com.societix.governance.domain.NoticePolicy;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Society notice periods. Callers run inside a tenant-bound transaction. */
@Repository
public class NoticePolicyRepository {

    private final JdbcTemplate jdbcTemplate;

    public NoticePolicyRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<NoticePolicy> find(UUID tenantId) {
        return jdbcTemplate.query(
                        """
                        SELECT minimum_notice_days, updated_by, updated_at
                        FROM governance_notice_policy WHERE tenant_id = ?
                        """,
                        (row, index) -> new NoticePolicy(
                                row.getInt("minimum_notice_days"),
                                false,
                                row.getObject("updated_by", UUID.class),
                                row.getObject("updated_at", Timestamp.class).toInstant()),
                        tenantId)
                .stream()
                .findFirst();
    }

    public void upsert(UUID tenantId, int minimumNoticeDays, UUID updatedBy) {
        jdbcTemplate.update(
                """
                INSERT INTO governance_notice_policy (tenant_id, minimum_notice_days, updated_by, updated_at)
                VALUES (?, ?, ?, now())
                ON CONFLICT (tenant_id) DO UPDATE SET
                    minimum_notice_days = EXCLUDED.minimum_notice_days,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = EXCLUDED.updated_at
                """,
                tenantId,
                minimumNoticeDays,
                updatedBy);
    }
}
