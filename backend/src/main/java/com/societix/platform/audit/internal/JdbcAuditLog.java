package com.societix.platform.audit.internal;

import com.societix.platform.audit.AuditLog;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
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
    public List<Entry> page(UUID tenantId, long after, int limit) {
        requireTenant(tenantId);
        return jdbc.query("""
                SELECT chain_position, action, operation_id, recorded_at,
                       encode(previous_hash, 'hex') AS previous_hash, encode(entry_hash, 'hex') AS entry_hash
                FROM audit_log WHERE tenant_id = ? AND chain_position > ?
                ORDER BY chain_position LIMIT ?
                """, (row, index) -> new Entry(
                row.getLong("chain_position"), row.getString("action"),
                row.getObject("operation_id", UUID.class), row.getObject("recorded_at", OffsetDateTime.class),
                row.getString("previous_hash"), row.getString("entry_hash")), tenantId, after, limit);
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

        return jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    SELECT chain_position, action, operation_id, recorded_at, previous_hash, entry_hash
                    FROM audit_log WHERE tenant_id = ? ORDER BY chain_position
                    """);
            statement.setObject(1, tenantId);
            statement.setFetchSize(500);
            return statement;
        }, (ResultSetExtractor<Verification>) rows -> verifyRows(rows, tenantId, checkpoint));
    }

    private Verification verifyRows(ResultSet rows, UUID tenantId, Checkpoint checkpoint) throws SQLException {
        var hasher = new AuditEntryHasher();
        byte[] previous = new byte[32];
        long count = 0;
        Long firstInvalid = null;
        boolean checkpointMatches = false;

        while (rows.next()) {
            count++;
            long position = rows.getLong("chain_position");
            byte[] storedPrevious = rows.getBytes("previous_hash");
            byte[] hash = rows.getBytes("entry_hash");
            if (firstInvalid == null && (position != count || !Arrays.equals(previous, storedPrevious)
                    || !hashMatches(rows, hasher, storedPrevious, tenantId, position, hash))) {
                firstInvalid = position;
            }
            if (position == checkpoint.position()) {
                checkpointMatches = HexFormat.of().formatHex(hash).equals(checkpoint.hash());
            }
            previous = hash;
        }
        return new Verification(checkpointMatches && firstInvalid == null, checkpointMatches,
                firstInvalid, count, count == 0 ? null : HexFormat.of().formatHex(previous));
    }

    private boolean hashMatches(ResultSet row, AuditEntryHasher hasher, byte[] previous,
                                UUID tenantId, long position, byte[] stored) throws SQLException {
        try {
            return Arrays.equals(stored, hasher.hash(previous, tenantId, position,
                    row.getObject("operation_id", UUID.class),
                    row.getObject("recorded_at", OffsetDateTime.class).toInstant(), row.getString("action")));
        } catch (ArithmeticException invalidTimestamp) {
            // PostgreSQL supports infinite timestamps, which do not encode as ordinary microseconds.
            return false;
        }
    }

    private void requireTenant(UUID tenantId) {
        String bound = jdbc.queryForObject("SELECT current_setting('app.tenant_id', true)", String.class);
        if (!tenantId.toString().equalsIgnoreCase(bound)) {
            throw new AccessDeniedException("Audit access requires the society's database transaction");
        }
    }
}
