package com.societix.platform.notification.internal;

import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The caller's own in-app inbox in the request society (SOC-32). The resident is the token's
 * {@code userId} and the society is the verified request society; neither comes from the request.
 * Another resident's notification is not found.
 */
@Service
public class ResidentInbox {

    private final JdbcTemplate jdbcTemplate;

    public ResidentInbox(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true)
    public CursorPage<InboxNotificationResponse> list(UUID residentId, String cursor, Integer limit, boolean unreadOnly) {
        UUID society = RequestTenantContext.require();
        int pageSize = Cursors.limit(limit);
        String key = Cursors.decode(cursor);
        List<Object> arguments = new ArrayList<>(List.of(society, residentId));
        StringBuilder sql = new StringBuilder(
                """
                SELECT id, title, body, resource_type, resource_id, created_at, read_at
                FROM resident_notification
                WHERE tenant_id = ? AND resident_id = ?
                """);
        if (unreadOnly) {
            sql.append(" AND read_at IS NULL");
        }
        if (key != null) {
            After after = After.parse(key);
            sql.append(" AND (created_at, id) < (?, ?)");
            arguments.add(Timestamp.from(after.createdAt()));
            arguments.add(after.id());
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ?");
        arguments.add(pageSize + 1);
        List<InboxNotificationResponse> rows = jdbcTemplate.query(sql.toString(), this::map, arguments.toArray());
        return CursorPage.of(rows, pageSize, row -> row.createdAt() + "|" + row.id());
    }

    @Transactional(readOnly = true)
    public long unreadCount(UUID residentId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM resident_notification WHERE tenant_id = ? AND resident_id = ? AND read_at IS NULL",
                Long.class, RequestTenantContext.require(), residentId);
    }

    /** Marks one notification read. Marking it again keeps the first read time. */
    @Transactional
    public InboxNotificationResponse markRead(UUID residentId, UUID notificationId) {
        UUID society = RequestTenantContext.require();
        jdbcTemplate.update(
                """
                UPDATE resident_notification SET read_at = now()
                WHERE tenant_id = ? AND resident_id = ? AND id = ? AND read_at IS NULL
                """,
                society, residentId, notificationId);
        List<InboxNotificationResponse> found = jdbcTemplate.query(
                """
                SELECT id, title, body, resource_type, resource_id, created_at, read_at
                FROM resident_notification WHERE tenant_id = ? AND resident_id = ? AND id = ?
                """,
                this::map, society, residentId, notificationId);
        if (found.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification was not found");
        }
        return found.getFirst();
    }

    /** Marks every unread notification read and says how many changed; a repeat changes none. */
    @Transactional
    public int markAllRead(UUID residentId) {
        return jdbcTemplate.update(
                "UPDATE resident_notification SET read_at = now() WHERE tenant_id = ? AND resident_id = ? AND read_at IS NULL",
                RequestTenantContext.require(), residentId);
    }

    private InboxNotificationResponse map(ResultSet rs, int rowNum) throws SQLException {
        Timestamp readAt = rs.getTimestamp("read_at");
        return new InboxNotificationResponse(
                rs.getObject("id", UUID.class),
                rs.getString("title"),
                rs.getString("body"),
                rs.getString("resource_type"),
                rs.getObject("resource_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                readAt == null ? null : readAt.toInstant());
    }

    private record After(Instant createdAt, UUID id) {
        static After parse(String key) {
            int separator = key.indexOf('|');
            if (separator < 0) {
                throw Cursors.invalidCursor();
            }
            try {
                return new After(Instant.parse(key.substring(0, separator)), UUID.fromString(key.substring(separator + 1)));
            } catch (DateTimeParseException | IllegalArgumentException exception) {
                throw Cursors.invalidCursor();
            }
        }
    }
}
