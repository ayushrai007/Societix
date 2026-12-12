package com.societix.governance.data;

import com.societix.governance.domain.Meeting;
import com.societix.governance.domain.MeetingType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Scheduled meetings. Callers run inside a tenant-bound transaction. */
@Repository
public class MeetingRepository {

    private static final String COLUMNS = """
            id, tenant_id, meeting_type, title, agenda, venue, scheduled_at, required_notice_days,
            scheduled_by, idempotency_key, created_at
            """;

    private final JdbcTemplate jdbcTemplate;

    public MeetingRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** Inserts the meeting unless its idempotency key is already used; returns whether it inserted. */
    public boolean insert(Meeting meeting) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO governance_meeting (
                            id, tenant_id, meeting_type, title, agenda, venue, scheduled_at,
                            required_notice_days, scheduled_by, idempotency_key, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                        """,
                        meeting.id(),
                        meeting.tenantId(),
                        meeting.type().name(),
                        meeting.title(),
                        meeting.agenda(),
                        meeting.venue(),
                        Timestamp.from(meeting.scheduledAt()),
                        meeting.requiredNoticeDays(),
                        meeting.scheduledBy(),
                        meeting.idempotencyKey(),
                        Timestamp.from(meeting.createdAt()))
                == 1;
    }

    public Optional<Meeting> findById(UUID tenantId, UUID meetingId) {
        return one("SELECT " + COLUMNS + " FROM governance_meeting WHERE tenant_id = ? AND id = ?", tenantId, meetingId);
    }

    public Optional<Meeting> findByIdempotencyKey(UUID tenantId, String idempotencyKey) {
        return one(
                "SELECT " + COLUMNS + " FROM governance_meeting WHERE tenant_id = ? AND idempotency_key = ?",
                tenantId,
                idempotencyKey);
    }

    private Optional<Meeting> one(String sql, Object... arguments) {
        return jdbcTemplate.query(sql, (row, index) -> map(row), arguments).stream().findFirst();
    }

    private static Meeting map(ResultSet row) throws SQLException {
        return new Meeting(
                row.getObject("id", UUID.class),
                row.getObject("tenant_id", UUID.class),
                MeetingType.valueOf(row.getString("meeting_type")),
                row.getString("title"),
                row.getString("agenda"),
                row.getString("venue"),
                row.getTimestamp("scheduled_at").toInstant(),
                row.getInt("required_notice_days"),
                row.getObject("scheduled_by", UUID.class),
                row.getString("idempotency_key"),
                row.getTimestamp("created_at").toInstant());
    }
}
