package com.societix.platform.audit;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditLogReader {

    private final JdbcTemplate jdbc;

    public AuditLogReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public List<AuditEntry> page(UUID tenantId, long after) {
        return jdbc.query("""
                SELECT chain_position, action, operation_id, recorded_at,
                       encode(previous_hash, 'hex') AS previous_hash, encode(entry_hash, 'hex') AS entry_hash
                FROM audit_log WHERE tenant_id = ? AND chain_position > ?
                ORDER BY chain_position LIMIT 100
                """, (row, index) -> new AuditEntry(
                row.getLong("chain_position"), row.getString("action"),
                row.getObject("operation_id", UUID.class), row.getObject("recorded_at", OffsetDateTime.class),
                row.getString("previous_hash"), row.getString("entry_hash")), tenantId, after);
    }

    @Transactional(readOnly = true)
    public AuditVerification verify(UUID tenantId) {
        return jdbc.queryForObject("""
                SELECT min(chain_position) FILTER (WHERE chain_position <> expected_position
                    OR previous_hash <> expected_previous_hash
                    OR entry_hash <> audit_entry_hash(previous_hash, tenant_id, chain_position,
                                                       operation_id, recorded_at, action)) AS first_invalid,
                    count(*) AS entry_count, max(encode(entry_hash, 'hex'))
                        FILTER (WHERE next_position IS NULL) AS head_hash
                FROM (
                    SELECT audit_log.*, row_number() OVER chain AS expected_position,
                        lag(entry_hash, 1, decode(repeat('00', 32), 'hex')) OVER chain AS expected_previous_hash,
                        lead(chain_position) OVER chain AS next_position
                    FROM audit_log WHERE tenant_id = ?
                    WINDOW chain AS (ORDER BY chain_position)
                ) AS entries
                """, (row, index) -> {
            Long firstInvalid = row.getObject("first_invalid", Long.class);
            return new AuditVerification(firstInvalid == null, firstInvalid,
                    row.getLong("entry_count"), row.getString("head_hash"));
        }, tenantId);
    }

    public record AuditEntry(long position, String action, UUID operationId, OffsetDateTime recordedAt,
                             String previousHash, String entryHash) {}

    public record AuditVerification(boolean valid, Long firstInvalidPosition, long entryCount, String headHash) {}
}
