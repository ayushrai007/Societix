package com.societix.platform.audit.internal;

import com.societix.platform.audit.AuditLog;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class JdbcAuditLog implements AuditLog {

    private final JdbcTemplate jdbc;

    JdbcAuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(UUID tenantId, Action action, UUID operationId) {
        requireTenant(tenantId);
        jdbc.update("""
                INSERT INTO audit_log (tenant_id, action, operation_id) VALUES (?, ?, ?)
                ON CONFLICT (tenant_id, action, operation_id) DO NOTHING
                """, tenantId, Objects.requireNonNull(action).name(), Objects.requireNonNull(operationId));
    }

    @Override
    @Transactional(readOnly = true)
    public List<Entry> page(UUID tenantId, long after) {
        requireTenant(tenantId);
        return jdbc.query("""
                SELECT chain_position, action, operation_id, recorded_at,
                       encode(previous_hash, 'hex') AS previous_hash, encode(entry_hash, 'hex') AS entry_hash
                FROM audit_log WHERE tenant_id = ? AND chain_position > ?
                ORDER BY chain_position LIMIT 100
                """, (row, index) -> new Entry(
                row.getLong("chain_position"), row.getString("action"),
                row.getObject("operation_id", UUID.class), row.getObject("recorded_at", OffsetDateTime.class),
                row.getString("previous_hash"), row.getString("entry_hash")), tenantId, after);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Checkpoint> checkpoint(UUID tenantId) {
        requireTenant(tenantId);
        return jdbc.query("""
                SELECT chain_position, encode(entry_hash, 'hex') AS hash
                FROM audit_log WHERE tenant_id = ? ORDER BY chain_position DESC LIMIT 1
                """, (row, index) -> new Checkpoint(tenantId, row.getLong("chain_position"), row.getString("hash")),
                tenantId).stream().findFirst();
    }

    @Override
    @Transactional(readOnly = true)
    public Verification verify(UUID tenantId, Checkpoint checkpoint) {
        requireTenant(tenantId);
        Objects.requireNonNull(checkpoint, "A trusted checkpoint is required");
        if (!tenantId.equals(checkpoint.tenantId())) {
            throw new AccessDeniedException("Audit checkpoint belongs to another society");
        }

        return jdbc.queryForObject("""
                SELECT min(chain_position) FILTER (WHERE chain_position <> expected_position
                    OR previous_hash <> expected_previous_hash
                    OR entry_hash <> audit_entry_hash(previous_hash, tenant_id, chain_position,
                                                       operation_id, recorded_at, action)) AS first_invalid,
                    count(*) AS entry_count, max(encode(entry_hash, 'hex'))
                        FILTER (WHERE next_position IS NULL) AS head_hash,
                    coalesce(bool_or(chain_position = ? AND encode(entry_hash, 'hex') = ?), false)
                        AS checkpoint_matches
                FROM (
                    SELECT audit_log.*, row_number() OVER chain AS expected_position,
                        lag(entry_hash, 1, decode(repeat('00', 32), 'hex')) OVER chain AS expected_previous_hash,
                        lead(chain_position) OVER chain AS next_position
                    FROM audit_log WHERE tenant_id = ?
                    WINDOW chain AS (ORDER BY chain_position)
                ) AS entries
                """, (row, index) -> {
            Long firstInvalid = row.getObject("first_invalid", Long.class);
            boolean checkpointMatches = row.getBoolean("checkpoint_matches");
            return new Verification(checkpointMatches && firstInvalid == null, checkpointMatches,
                    firstInvalid, row.getLong("entry_count"), row.getString("head_hash"));
        }, checkpoint.position(), checkpoint.hash(), tenantId);
    }

    private void requireTenant(UUID tenantId) {
        String bound = jdbc.queryForObject("SELECT current_setting('app.tenant_id', true)", String.class);
        if (!tenantId.toString().equalsIgnoreCase(bound)) {
            throw new AccessDeniedException("Audit access requires the society's database transaction");
        }
    }
}
