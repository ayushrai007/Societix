package com.societix.governance.data;

import com.societix.governance.domain.Notice;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** General notices and their frozen deliveries (SOC-166), in the society bound to the transaction. */
@Repository
public class NoticeRepository {

    private static final String SELECT = """
            SELECT id, kind, audience, title, body_markdown, expires_on, status, version, corrects_notice_id,
                   created_by_membership_id, created_at, updated_at, published_by_membership_id, published_at,
                   recipient_count
            FROM governance_notice
            """;

    /** A notice as one of its recipients sees it. */
    public record Received(Notice notice, Instant readAt) {}

    /** One frozen recipient of a published notice. */
    public record Delivery(UUID residentId, String preferredChannel, String firstChannel, UUID notificationEventId,
                           Instant queuedAt, Instant readAt) {}

    private final JdbcTemplate jdbcTemplate;

    public NoticeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(UUID tenantId, Notice notice) {
        jdbcTemplate.update(
                """
                INSERT INTO governance_notice(
                    id, tenant_id, kind, audience, title, body_markdown, expires_on, status, version,
                    corrects_notice_id, created_by_membership_id, created_at, updated_at,
                    published_by_membership_id, published_at, recipient_count)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                notice.id(), tenantId, notice.kind().name(), notice.audience().name(), notice.title(),
                notice.bodyMarkdown(), notice.expiresOn(), notice.status().name(), notice.version(),
                notice.correctsNoticeId(), notice.createdByMembershipId(), Timestamp.from(notice.createdAt()),
                Timestamp.from(notice.updatedAt()), notice.publishedByMembershipId(), timestamp(notice.publishedAt()),
                notice.recipientCount());
    }

    public Optional<Notice> find(UUID id) {
        return jdbcTemplate.query(SELECT + " WHERE id = ?", this::map, id).stream().findFirst();
    }

    public Optional<Notice> lock(UUID id) {
        return jdbcTemplate.query(SELECT + " WHERE id = ? FOR UPDATE", this::map, id).stream().findFirst();
    }

    public List<Notice> page(Notice.Status status, int page, int size) {
        return status == null
                ? jdbcTemplate.query(SELECT + " ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
                        this::map, size + 1, (long) page * size)
                : jdbcTemplate.query(SELECT + " WHERE status = ? ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
                        this::map, status.name(), size + 1, (long) page * size);
    }

    public List<Notice> corrections(UUID noticeId) {
        return jdbcTemplate.query(SELECT + " WHERE corrects_notice_id = ? ORDER BY published_at, id", this::map, noticeId);
    }

    /** Updates a draft if it is still at {@code expectedVersion}; returns false otherwise. */
    public boolean updateDraft(Notice draft, long expectedVersion) {
        return jdbcTemplate.update(
                """
                UPDATE governance_notice
                SET kind = ?, audience = ?, title = ?, body_markdown = ?, expires_on = ?, version = version + 1,
                    updated_at = now()
                WHERE id = ? AND status = 'DRAFT' AND version = ?
                """,
                draft.kind().name(), draft.audience().name(), draft.title(), draft.bodyMarkdown(), draft.expiresOn(),
                draft.id(), expectedVersion) == 1;
    }

    public boolean publish(UUID id, long expectedVersion, UUID publishedBy, Instant at, int recipientCount) {
        return jdbcTemplate.update(
                """
                UPDATE governance_notice
                SET status = 'PUBLISHED', version = version + 1, updated_at = ?, published_by_membership_id = ?,
                    published_at = ?, recipient_count = ?
                WHERE id = ? AND status = 'DRAFT' AND version = ?
                """,
                Timestamp.from(at), publishedBy, Timestamp.from(at), recipientCount, id, expectedVersion) == 1;
    }

    public void insertDelivery(UUID tenantId, UUID noticeId, Delivery delivery) {
        jdbcTemplate.update(
                """
                INSERT INTO governance_notice_delivery(
                    tenant_id, notice_id, resident_id, preferred_channel, first_channel, notification_event_id,
                    queued_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                tenantId, noticeId, delivery.residentId(), delivery.preferredChannel(), delivery.firstChannel(),
                delivery.notificationEventId(), Timestamp.from(delivery.queuedAt()));
    }

    /** Every frozen recipient of the notice, by resident id. */
    public List<UUID> recipientIds(UUID noticeId) {
        return jdbcTemplate.queryForList(
                "SELECT resident_id FROM governance_notice_delivery WHERE notice_id = ? ORDER BY resident_id",
                UUID.class, noticeId);
    }

    /** One page of the notice's recipients by resident id; {@code read} filters on whether they read it. */
    public List<Delivery> deliveries(UUID noticeId, Boolean read, int page, int size) {
        String filter = read == null ? "" : read ? " AND read_at IS NOT NULL" : " AND read_at IS NULL";
        return jdbcTemplate.query(
                "SELECT resident_id, preferred_channel, first_channel, notification_event_id, queued_at, read_at "
                        + "FROM governance_notice_delivery WHERE notice_id = ?" + filter
                        + " ORDER BY resident_id LIMIT ? OFFSET ?",
                (rs, row) -> new Delivery(
                        rs.getObject("resident_id", UUID.class),
                        rs.getString("preferred_channel"),
                        rs.getString("first_channel"),
                        rs.getObject("notification_event_id", UUID.class),
                        rs.getTimestamp("queued_at").toInstant(),
                        instant(rs, "read_at")),
                noticeId, size + 1, (long) page * size);
    }

    /** Published notices sent to the resident, newest first. */
    public List<Received> sentTo(UUID residentId, int limit) {
        return jdbcTemplate.query(
                "SELECT n.*, d.read_at AS delivery_read_at FROM (" + SELECT + ") n "
                        + "JOIN governance_notice_delivery d ON d.notice_id = n.id AND d.resident_id = ? "
                        + "ORDER BY n.published_at DESC, n.id LIMIT ?",
                (rs, row) -> new Received(map(rs, row), instant(rs, "delivery_read_at")),
                residentId, limit);
    }

    public Optional<Received> sentTo(UUID residentId, UUID noticeId) {
        return jdbcTemplate.query(
                        "SELECT n.*, d.read_at AS delivery_read_at FROM (" + SELECT + ") n "
                                + "JOIN governance_notice_delivery d ON d.notice_id = n.id AND d.resident_id = ? "
                                + "WHERE n.id = ?",
                        (rs, row) -> new Received(map(rs, row), instant(rs, "delivery_read_at")),
                        residentId, noticeId)
                .stream()
                .findFirst();
    }

    /** Records the first read; returns false if the resident is not a recipient or read it before. */
    public boolean markRead(UUID residentId, UUID noticeId) {
        return jdbcTemplate.update(
                "UPDATE governance_notice_delivery SET read_at = now() "
                        + "WHERE notice_id = ? AND resident_id = ? AND read_at IS NULL",
                noticeId, residentId) == 1;
    }

    private Notice map(ResultSet rs, int row) throws SQLException {
        return new Notice(
                rs.getObject("id", UUID.class),
                Notice.Kind.valueOf(rs.getString("kind")),
                Notice.Audience.valueOf(rs.getString("audience")),
                rs.getString("title"),
                rs.getString("body_markdown"),
                rs.getObject("expires_on", LocalDate.class),
                Notice.Status.valueOf(rs.getString("status")),
                rs.getLong("version"),
                rs.getObject("corrects_notice_id", UUID.class),
                rs.getObject("created_by_membership_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                rs.getObject("published_by_membership_id", UUID.class),
                instant(rs, "published_at"),
                rs.getObject("recipient_count", Integer.class));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
