package com.societix.governance.data;

import com.societix.governance.domain.Minutes;
import com.societix.governance.domain.MinutesConfirmers;
import com.societix.governance.domain.MinutesRevision;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Meeting minutes, their revisions and who may confirm them (SOC-168). Callers bind the society first.
 * V57's and V64's triggers keep the current revision, the state machine, the version and the confirmers'
 * rules; this class only asks for each change.
 */
@Repository
public class MinutesRepository {

    private static final String MINUTES = """
            SELECT id, meeting_id, status, version, current_revision, created_by, created_at, updated_at,
                   circulated_revision, circulated_notice_id, circulated_by, circulated_at, circulation_count,
                   confirmed_revision, confirming_meeting_id, confirmed_by, confirmed_at, text_sha256, document_id,
                   document_version_id, pdf_file_id, pdf_sha256
            FROM governance_minutes
            """;
    private static final String REVISION = """
            SELECT id, minutes_id, revision_number, body_markdown, source, note, created_by, created_at
            FROM governance_minutes_revision
            """;

    private final JdbcTemplate jdbc;

    public MinutesRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The meeting's minutes, locked for a change when {@code lock} is set. */
    public Optional<Minutes> forMeeting(UUID tenantId, UUID meetingId, boolean lock) {
        return jdbc.query(MINUTES + " WHERE tenant_id = ? AND meeting_id = ?" + (lock ? " FOR UPDATE" : ""),
                MinutesRepository::minutes, tenantId, meetingId).stream().findFirst();
    }

    /** Inserts empty draft minutes for the meeting; false when the meeting already has minutes. */
    public boolean insert(UUID tenantId, UUID id, UUID meetingId, UUID createdBy) {
        return jdbc.update("""
                INSERT INTO governance_minutes (tenant_id, id, meeting_id, created_by) VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant_id, meeting_id) DO NOTHING
                """, tenantId, id, meetingId, createdBy) == 1;
    }

    /** Appends the next revision; the trigger makes it current and reopens circulated minutes. */
    public void insertRevision(UUID tenantId, UUID id, UUID minutesId, long number, String bodyMarkdown,
            MinutesRevision.Source source, String note, UUID createdBy) {
        jdbc.update("""
                INSERT INTO governance_minutes_revision
                    (tenant_id, id, minutes_id, revision_number, body_markdown, source, note, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, tenantId, id, minutesId, number, bodyMarkdown, source.name(), note, createdBy);
    }

    /** Records a circulation of the current revision; false when the minutes changed since {@code version}. */
    public boolean circulate(UUID tenantId, UUID minutesId, long version, long revision, UUID noticeId,
            UUID circulatedBy, Instant circulatedAt) {
        return jdbc.update("""
                UPDATE governance_minutes SET status = 'CIRCULATED', circulated_revision = ?, circulated_notice_id = ?,
                    circulated_by = ?, circulated_at = ?, circulation_count = circulation_count + 1
                WHERE tenant_id = ? AND id = ? AND version = ? AND status = 'DRAFT'
                """, revision, noticeId, circulatedBy, Timestamp.from(circulatedAt), tenantId, minutesId, version) == 1;
    }

    /** Records the confirmation; false when the minutes changed since {@code version}. */
    public boolean confirm(UUID tenantId, UUID minutesId, long version, Minutes.Confirmation confirmation) {
        return jdbc.update("""
                UPDATE governance_minutes SET status = 'CONFIRMED', confirmed_revision = ?, confirming_meeting_id = ?,
                    confirmed_by = ?, confirmed_at = ?, text_sha256 = ?, document_id = ?, document_version_id = ?,
                    pdf_file_id = ?, pdf_sha256 = ?
                WHERE tenant_id = ? AND id = ? AND version = ? AND status = 'CIRCULATED'
                """, confirmation.revision(), confirmation.confirmingMeetingId(), confirmation.confirmedBy(),
                Timestamp.from(confirmation.confirmedAt()), confirmation.textSha256(), confirmation.documentId(),
                confirmation.documentVersionId(), confirmation.pdfFileId(), confirmation.pdfSha256(),
                tenantId, minutesId, version) == 1;
    }

    /**
     * Serializes changes of the society's confirmers with confirmations, until the transaction ends: a
     * change takes the lock alone ({@code shared} false), a confirmation shares it. V64's triggers take the
     * same lock: alone for every change of the society default, and shared for every confirmation, so one
     * written straight to the table is serialized too. A confirmation takes it after locking its minutes
     * row, the order a direct UPDATE has (V64's lock order).
     */
    public void lockSocietyConfirmers(UUID tenantId, boolean shared) {
        jdbc.query("SELECT " + (shared ? "pg_advisory_xact_lock_shared" : "pg_advisory_xact_lock")
                + "(hashtextextended(?, 0))", row -> null, "governance_minutes_confirmers:" + tenantId);
    }

    /** The newest confirmers list of the scope: the society default when {@code minutesId} is null. */
    public MinutesConfirmers confirmers(UUID tenantId, UUID minutesId) {
        return jdbc.query("""
                SELECT id, minutes_id, version, membership_ids, named_by, named_at FROM governance_minutes_confirmers
                WHERE tenant_id = ? AND minutes_id IS NOT DISTINCT FROM ?::uuid ORDER BY version DESC LIMIT 1
                """, MinutesRepository::confirmers, tenantId, minutesId).stream().findFirst()
                .orElseGet(() -> MinutesConfirmers.none(minutesId));
    }

    /** Adds the scope's next list; V64's trigger checks its version and its members. */
    public void insertConfirmers(UUID tenantId, UUID id, UUID minutesId, long version, List<UUID> membershipIds,
            UUID namedBy) {
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO governance_minutes_confirmers (tenant_id, id, minutes_id, version, membership_ids, named_by)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """);
            statement.setObject(1, tenantId);
            statement.setObject(2, id);
            statement.setObject(3, minutesId, Types.OTHER);
            statement.setLong(4, version);
            statement.setArray(5, connection.createArrayOf("uuid", membershipIds.toArray()));
            statement.setObject(6, namedBy);
            return statement;
        });
    }

    public Optional<MinutesRevision> revision(UUID tenantId, UUID minutesId, long number) {
        return jdbc.query(REVISION + " WHERE tenant_id = ? AND minutes_id = ? AND revision_number = ?",
                MinutesRepository::revision, tenantId, minutesId, number).stream().findFirst();
    }

    /** Up to {@code limit} revisions numbered below {@code before} (all when null), newest first. */
    public List<MinutesRevision> revisions(UUID tenantId, UUID minutesId, Long before, int limit) {
        return before == null
                ? jdbc.query(REVISION + " WHERE tenant_id = ? AND minutes_id = ? ORDER BY revision_number DESC LIMIT ?",
                        MinutesRepository::revision, tenantId, minutesId, limit)
                : jdbc.query(REVISION + " WHERE tenant_id = ? AND minutes_id = ? AND revision_number < ?"
                                + " ORDER BY revision_number DESC LIMIT ?",
                        MinutesRepository::revision, tenantId, minutesId, before, limit);
    }

    private static Minutes minutes(ResultSet row, int index) throws SQLException {
        Timestamp circulatedAt = row.getTimestamp("circulated_at");
        Timestamp confirmedAt = row.getTimestamp("confirmed_at");
        Minutes.Circulation circulation = circulatedAt == null ? null : new Minutes.Circulation(
                row.getLong("circulated_revision"),
                row.getObject("circulated_notice_id", UUID.class),
                row.getObject("circulated_by", UUID.class),
                circulatedAt.toInstant(),
                row.getInt("circulation_count"));
        Minutes.Confirmation confirmation = confirmedAt == null ? null : new Minutes.Confirmation(
                row.getLong("confirmed_revision"),
                row.getObject("confirming_meeting_id", UUID.class),
                row.getObject("confirmed_by", UUID.class),
                confirmedAt.toInstant(),
                row.getString("text_sha256"),
                row.getObject("document_id", UUID.class),
                row.getObject("document_version_id", UUID.class),
                row.getObject("pdf_file_id", UUID.class),
                row.getString("pdf_sha256"));
        return new Minutes(
                row.getObject("id", UUID.class),
                row.getObject("meeting_id", UUID.class),
                Minutes.Status.valueOf(row.getString("status")),
                row.getLong("version"),
                row.getLong("current_revision"),
                row.getObject("created_by", UUID.class),
                row.getTimestamp("created_at").toInstant(),
                row.getTimestamp("updated_at").toInstant(),
                circulation,
                confirmation);
    }

    private static MinutesConfirmers confirmers(ResultSet row, int index) throws SQLException {
        Array ids = row.getArray("membership_ids");
        return new MinutesConfirmers(
                row.getObject("id", UUID.class),
                row.getObject("minutes_id", UUID.class),
                row.getLong("version"),
                Arrays.stream((Object[]) ids.getArray()).map(UUID.class::cast).toList(),
                row.getObject("named_by", UUID.class),
                row.getTimestamp("named_at").toInstant());
    }

    private static MinutesRevision revision(ResultSet row, int index) throws SQLException {
        return new MinutesRevision(
                row.getObject("id", UUID.class),
                row.getObject("minutes_id", UUID.class),
                row.getLong("revision_number"),
                row.getString("body_markdown"),
                MinutesRevision.Source.valueOf(row.getString("source")),
                row.getString("note"),
                row.getObject("created_by", UUID.class),
                row.getTimestamp("created_at").toInstant());
    }
}
