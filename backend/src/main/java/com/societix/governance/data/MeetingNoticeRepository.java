package com.societix.governance.data;

import com.societix.governance.domain.DeliveryGroup;
import com.societix.governance.domain.DeliveryProof;
import com.societix.governance.domain.MeetingNotice;
import com.societix.governance.domain.NoticeRecipient;
import com.societix.platform.notification.NotificationDispatch;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    /**
     * Meeting IDs of the notices sent to {@code residentId}, newest notice first, at most {@code limit}.
     * Only the residents a notice was addressed to have a recipient row, whichever channel delivered it.
     */
    public List<UUID> meetingIdsSentTo(UUID tenantId, UUID residentId, int limit) {
        return jdbcTemplate.queryForList(
                """
                SELECT notice.meeting_id
                FROM governance_notice_recipient recipient
                JOIN governance_meeting_notice notice
                  ON notice.tenant_id = recipient.tenant_id AND notice.id = recipient.notice_id
                WHERE recipient.tenant_id = ? AND recipient.resident_id = ?
                ORDER BY notice.issued_at DESC, notice.id
                LIMIT ?
                """,
                UUID.class,
                tenantId,
                residentId,
                limit);
    }

    /** Whether the notice was addressed to {@code residentId}. */
    public boolean wasSentTo(UUID tenantId, UUID noticeId, UUID residentId) {
        Boolean sent = jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM governance_notice_recipient
                    WHERE tenant_id = ? AND notice_id = ? AND resident_id = ?)
                """,
                Boolean.class,
                tenantId,
                noticeId,
                residentId);
        return Boolean.TRUE.equals(sent);
    }

    /**
     * IDs of the meetings whose notice was issued at or after {@code since}, oldest notice first. Used by
     * the committee handover pack to list the notices sent during the outgoing committee's term.
     */
    public List<UUID> meetingIdsNoticedSince(UUID tenantId, Instant since) {
        return jdbcTemplate.query(
                """
                SELECT meeting_id FROM governance_meeting_notice
                WHERE tenant_id = ? AND issued_at >= ?
                ORDER BY issued_at, id
                """,
                (row, index) -> row.getObject("meeting_id", UUID.class),
                tenantId,
                Timestamp.from(since));
    }

    /**
     * The society membership of each of the notice's recipients, keyed by resident ID. A recipient's
     * active membership wins; otherwise their most recent one. A resident with no membership left in the
     * society is absent from the map.
     */
    public Map<UUID, UUID> recipientMemberships(UUID tenantId, UUID noticeId) {
        Map<UUID, UUID> memberships = new HashMap<>();
        jdbcTemplate.query(
                """
                SELECT recipient.resident_id, membership.id AS membership_id
                FROM governance_notice_recipient recipient
                JOIN LATERAL (
                    SELECT candidate.id FROM society_membership candidate
                    WHERE candidate.tenant_id = recipient.tenant_id AND candidate.identity_id = recipient.resident_id
                    ORDER BY candidate.status IN ('APPROVED', 'SUSPENDED', 'PENDING') DESC,
                             candidate.requested_at DESC, candidate.id
                    LIMIT 1
                ) membership ON true
                WHERE recipient.tenant_id = ? AND recipient.notice_id = ?
                """,
                row -> {
                    memberships.put(
                            row.getObject("resident_id", UUID.class), row.getObject("membership_id", UUID.class));
                },
                tenantId,
                noticeId);
        return memberships;
    }

    /**
     * One page of the notice's recipients, ordered by resident ID. That is the last column of the primary
     * key, so the order is total and stable. The key's index finds the notice's rows.
     */
    public List<NoticeRecipient> recipientPage(UUID tenantId, UUID noticeId, int limit, long offset) {
        return jdbcTemplate.query(
                """
                SELECT resident_id, preferred_channel, first_channel, notification_event_id, queued_at
                FROM governance_notice_recipient
                WHERE tenant_id = ? AND notice_id = ?
                ORDER BY resident_id
                LIMIT ? OFFSET ?
                """,
                (row, index) -> new NoticeRecipient(
                        row.getObject("resident_id", UUID.class),
                        row.getString("preferred_channel"),
                        row.getString("first_channel"),
                        row.getObject("notification_event_id", UUID.class),
                        row.getTimestamp("queued_at").toInstant()),
                tenantId,
                noticeId,
                limit,
                offset);
    }

    /**
     * Counts all of the notice's recipients by their delivery facts. The database returns one row per
     * distinct combination of first channel, outbox state and channel attempts, not one per recipient,
     * and it applies no outcome rules: {@link DeliveryProof#outcomeOf} does that for each group.
     */
    public List<DeliveryGroup> deliveryGroups(UUID tenantId, UUID noticeId) {
        return jdbcTemplate.query(
                """
                SELECT first_channel, state, attempts, count(*) AS recipients
                FROM (
                    SELECT recipient.first_channel,
                           %s AS state,
                           ARRAY(
                               SELECT concat_ws(':', attempt.channel_key, attempt.attempt_number, attempt.status)
                               FROM notification_delivery_attempt attempt
                               WHERE attempt.tenant_id = recipient.tenant_id
                                 AND attempt.event_id = recipient.notification_event_id
                               ORDER BY attempt.channel_key, attempt.attempt_number
                           ) AS attempts
                    FROM governance_notice_recipient recipient
                    JOIN outbox ON outbox.id = recipient.notification_event_id
                               AND outbox.tenant_id = recipient.tenant_id
                    %s
                    WHERE recipient.tenant_id = ? AND recipient.notice_id = ?
                ) facts
                GROUP BY first_channel, state, attempts
                """.formatted(NotificationDispatch.OUTBOX_STATE_SQL, NotificationDispatch.FALLBACK_JOIN_SQL),
                (row, index) -> new DeliveryGroup(
                        row.getString("first_channel"),
                        NotificationDispatch.OutboxState.valueOf(row.getString("state")),
                        Arrays.stream((String[]) row.getArray("attempts").getArray())
                                .map(MeetingNoticeRepository::attemptState)
                                .toList(),
                        row.getInt("recipients")),
                tenantId,
                noticeId);
    }

    private static DeliveryProof.AttemptState attemptState(String encoded) {
        String[] parts = encoded.split(":");
        return new DeliveryProof.AttemptState(parts[0], Integer.parseInt(parts[1]), parts[2]);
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
