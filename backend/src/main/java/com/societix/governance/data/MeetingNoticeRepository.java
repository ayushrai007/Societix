package com.societix.governance.data;

import com.societix.governance.domain.MeetingNotice;
import com.societix.governance.domain.NoticeRecipient;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Issued notices and their recipients (append-only). Callers run inside a tenant-bound transaction. */
@Repository
public class MeetingNoticeRepository {

    private final JdbcTemplate jdbcTemplate;

    public MeetingNoticeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Inserts the meeting's notice unless one already exists; returns whether it inserted. A concurrent
     * issuer waits on the unique index and then inserts nothing.
     */
    public boolean insertNotice(UUID tenantId, MeetingNotice notice) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO governance_meeting_notice (
                            id, tenant_id, meeting_id, title, body, required_notice_days,
                            recipient_count, issued_by, issued_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, meeting_id) DO NOTHING
                        """,
                        notice.id(),
                        tenantId,
                        notice.meetingId(),
                        notice.title(),
                        notice.body(),
                        notice.requiredNoticeDays(),
                        notice.recipientCount(),
                        notice.issuedBy(),
                        Timestamp.from(notice.issuedAt()))
                == 1;
    }

    public Optional<MeetingNotice> findByMeeting(UUID tenantId, UUID meetingId) {
        return jdbcTemplate.query(
                        """
                        SELECT id, meeting_id, title, body, required_notice_days, recipient_count,
                               issued_by, issued_at
                        FROM governance_meeting_notice WHERE tenant_id = ? AND meeting_id = ?
                        """,
                        (row, index) -> mapNotice(row),
                        tenantId,
                        meetingId)
                .stream()
                .findFirst();
    }

    public void insertRecipient(UUID tenantId, UUID noticeId, NoticeRecipient recipient) {
        jdbcTemplate.update(
                """
                INSERT INTO governance_notice_recipient (
                    tenant_id, notice_id, resident_id, preferred_channel, first_channel,
                    notification_event_id, queued_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                tenantId,
                noticeId,
                recipient.residentId(),
                recipient.preferredChannel(),
                recipient.firstChannel(),
                recipient.notificationEventId(),
                Timestamp.from(recipient.queuedAt()));
    }

    /** Every recipient of the notice, ordered by resident ID. */
    public List<NoticeRecipient> recipients(UUID tenantId, UUID noticeId) {
        return jdbcTemplate.query(
                """
                SELECT resident_id, preferred_channel, first_channel, notification_event_id, queued_at
                FROM governance_notice_recipient
                WHERE tenant_id = ? AND notice_id = ?
                ORDER BY resident_id
                """,
                (row, index) -> new NoticeRecipient(
                        row.getObject("resident_id", UUID.class),
                        row.getString("preferred_channel"),
                        row.getString("first_channel"),
                        row.getObject("notification_event_id", UUID.class),
                        row.getTimestamp("queued_at").toInstant()),
                tenantId,
                noticeId);
    }

    private static MeetingNotice mapNotice(ResultSet row) throws SQLException {
        return new MeetingNotice(
                row.getObject("id", UUID.class),
                row.getObject("meeting_id", UUID.class),
                row.getString("title"),
                row.getString("body"),
                row.getInt("required_notice_days"),
                row.getInt("recipient_count"),
                row.getObject("issued_by", UUID.class),
                row.getTimestamp("issued_at").toInstant());
    }
}
