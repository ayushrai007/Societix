package com.societix.platform.notification;

import com.societix.platform.identity.domain.TenantSql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read access to SOC-31's per-event delivery attempt log, so modules can report proof of delivery
 * without keeping a second log. Runs inside the caller's transaction under row-level security.
 */
@Service
public class NotificationDeliveryLog {

    private final JdbcTemplate jdbcTemplate;
    private final TenantSql tenantSql;

    public NotificationDeliveryLog(JdbcTemplate jdbcTemplate, TenantSql tenantSql) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSql = tenantSql;
    }

    /**
     * Every attempt for each of {@code eventIds}, oldest first. Events with no attempt yet (still
     * queued in the outbox) map to an empty list.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<UUID, List<NotificationDeliveryAttempt>> attemptsByEvent(UUID societyId, Collection<UUID> eventIds) {
        tenantSql.setTenant(societyId);
        Map<UUID, List<NotificationDeliveryAttempt>> attempts = new LinkedHashMap<>();
        eventIds.forEach(eventId -> attempts.put(eventId, new ArrayList<>()));
        if (eventIds.isEmpty()) {
            return attempts;
        }
        UUID[] ids = eventIds.toArray(UUID[]::new);
        jdbcTemplate.query(
                connection -> {
                    var statement = connection.prepareStatement(
                            """
                            SELECT event_id, channel_key, attempt_number, status, attempted_at,
                                   delivered_at, updated_at
                            FROM notification_delivery_attempt
                            WHERE tenant_id = ? AND event_id = ANY (?)
                            ORDER BY event_id, attempted_at, attempt_number, channel_key
                            """);
                    statement.setObject(1, societyId);
                    statement.setArray(2, connection.createArrayOf("uuid", ids));
                    return statement;
                },
                row -> {
                    NotificationDeliveryAttempt attempt = map(row);
                    attempts.computeIfAbsent(attempt.eventId(), ignored -> new ArrayList<>()).add(attempt);
                });
        return attempts;
    }

    private static NotificationDeliveryAttempt map(ResultSet row) throws SQLException {
        return new NotificationDeliveryAttempt(
                row.getObject("event_id", UUID.class),
                row.getString("channel_key"),
                row.getInt("attempt_number"),
                row.getString("status"),
                instant(row.getTimestamp("attempted_at")),
                instant(row.getTimestamp("delivered_at")),
                instant(row.getTimestamp("updated_at")));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
