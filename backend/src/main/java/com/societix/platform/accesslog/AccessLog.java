package com.societix.platform.accesslog;

import com.societix.platform.error.TraceId;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records who read personal or bulk data, and why (SOC-144, PLT-14). A caller writes the row in the
 * same transaction as the read, so a read whose row cannot be written fails. Rows cannot be changed or
 * removed, and each finished day is sealed into the audit chain by {@link AccessLogCheckpoints}.
 */
@Service
public class AccessLog {

    private static final Pattern TRACE = Pattern.compile("[0-9a-f]{32}");

    public enum Kind { PHONE_REVEAL, EXPORT, DOWNLOAD, COPILOT_QUERY, DIRECTORY_SEARCH, RETAINED_IMPORT_READ }

    /** One access. {@code subjectType} and {@code subjectId} name what was read, or are both null. */
    public record Entry(long id, Kind kind, UUID actorIdentityId, UUID actorMembershipId, String subjectType,
                        UUID subjectId, String purpose, String traceId, OffsetDateTime recordedAt) {}

    private final JdbcTemplate jdbc;

    public AccessLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Writes one row in the caller's transaction, which must already run in {@code tenantId}. The actor
     * is the verified identity of the request; their approved membership in the society is recorded too.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID tenantId, UUID actorIdentityId, Kind kind, String subjectType, UUID subjectId, String purpose) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("An access needs a purpose");
        }
        // Shared form of the sealer's lock: a day is sealed only once every write already under way has
        // committed, and a write that starts later gets a recorded_at after the sealed day.
        jdbc.queryForObject("SELECT pg_advisory_xact_lock_shared(hashtextextended('societix.access-log:' || ?, 0))::text",
                String.class, tenantId.toString());
        jdbc.update("""
                INSERT INTO access_log
                    (tenant_id, kind, actor_identity_id, actor_membership_id, subject_type, subject_id, purpose, trace_id)
                VALUES (?, ?, ?,
                        (SELECT sm.id FROM society_membership sm
                         WHERE sm.tenant_id = ? AND sm.identity_id = ? AND sm.status = 'APPROVED' LIMIT 1),
                        ?, ?, ?, ?)
                """,
                tenantId, kind.name(), actorIdentityId, tenantId, actorIdentityId,
                subjectType, subjectId, purpose.strip(), traceId());
    }

    /** Up to {@code limit} rows after {@code afterId}, oldest first. */
    @Transactional(readOnly = true)
    public List<Entry> page(UUID tenantId, long afterId, int limit) {
        return jdbc.query("""
                SELECT id, kind, actor_identity_id, actor_membership_id, subject_type, subject_id, purpose,
                       trace_id, recorded_at
                FROM access_log WHERE tenant_id = ? AND id > ? ORDER BY id LIMIT ?
                """, (row, index) -> new Entry(
                        row.getLong("id"), Kind.valueOf(row.getString("kind")),
                        row.getObject("actor_identity_id", UUID.class), row.getObject("actor_membership_id", UUID.class),
                        row.getString("subject_type"), row.getObject("subject_id", UUID.class),
                        row.getString("purpose"), row.getString("trace_id"),
                        row.getObject("recorded_at", OffsetDateTime.class)),
                tenantId, afterId, limit);
    }

    /** The request's trace ID, so a row can be matched with the logs; background work gets a new one. */
    private static String traceId() {
        String current = MDC.get(TraceId.MDC_KEY);
        return current != null && TRACE.matcher(current).matches()
                ? current
                : UUID.randomUUID().toString().replace("-", "");
    }
}
