package com.societix.helpdesk.data;

import com.societix.helpdesk.domain.Category;
import com.societix.helpdesk.domain.Ticket;
import com.societix.helpdesk.domain.TicketPriority;
import com.societix.helpdesk.domain.TicketStatus;
import com.societix.helpdesk.domain.TicketVisibility;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Tickets with their categories, append-only history, comments and attachments. Every query runs in
 * a transaction already bound to the society, so row-level security keeps it to that society.
 */
@Repository
public class TicketRepository {

    private static final String SELECT = """
            SELECT ticket.id, ticket.reference, ticket.title, ticket.description, ticket.category_id,
                   category.name AS category_name, ticket.subcategory_id, subcategory.name AS subcategory_name,
                   ticket.unit_id, ticket.location_label, ticket.priority, ticket.visibility, ticket.workflow_status AS status,
                   ticket.version, ticket.raised_by_membership_id, ticket.assignee_membership_id,
                   ticket.created_at, ticket.updated_at, ticket.first_response_due_at, ticket.resolution_due_at,
                   ticket.first_responded_at, ticket.sla_rule_version, ticket.resolved_at, ticket.closed_at
            FROM ticket
            JOIN ticket_category category
                ON category.tenant_id = ticket.tenant_id AND category.id = ticket.category_id
            LEFT JOIN ticket_category subcategory
                ON subcategory.tenant_id = ticket.tenant_id AND subcategory.id = ticket.subcategory_id
            """;
    private static final String BY_ID = " WHERE ticket.id = ?";
    private static final String PAGE = " LIMIT ? OFFSET ?";
    private static final String SELECT_CATEGORY = "SELECT id, parent_id, name, active FROM ticket_category";
    private static final String INSERT_TICKET = """
            INSERT INTO ticket(id, tenant_id, reference, title, description, category_id, subcategory_id, unit_id,
                               location_label, priority, visibility, workflow_status, raised_by_membership_id, created_at,
                               updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
    private static final String NEXT_NUMBER = """
            INSERT INTO ticket_sequence (tenant_id, year, last_value) VALUES (?, ?, 1)
            ON CONFLICT (tenant_id, year) DO UPDATE SET last_value = ticket_sequence.last_value + 1
            RETURNING last_value
            """;
    /** A resolution keeps its time when the ticket moves on; a closing time is cleared by a reopen. */
    private static final String CHANGE_STATUS = """
            UPDATE ticket
            SET workflow_status = ?, updated_at = ?, resolved_at = coalesce(?, resolved_at), closed_at = ?,
                first_responded_at = coalesce(first_responded_at, ?), version = version + 1
            WHERE id = ?
            """;
    private static final RowMapper<Category> CATEGORY = (rs, row) -> new Category(rs.getObject("id", UUID.class),
            rs.getObject("parent_id", UUID.class), rs.getString("name"), rs.getBoolean("active"));

    private final JdbcTemplate jdbcTemplate;

    public TicketRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void seedDefaultCategories(UUID tenantId) {
        jdbcTemplate.query("SELECT seed_ticket_categories(?)", row -> {}, tenantId);
    }

    public List<Category> categories() {
        return jdbcTemplate.query(SELECT_CATEGORY + " ORDER BY name, id", CATEGORY);
    }

    public Optional<Category> category(UUID categoryId) {
        return jdbcTemplate.query(SELECT_CATEGORY + " WHERE id = ?", CATEGORY, categoryId).stream().findFirst();
    }

    public Optional<Category> categoryByLegacyCode(String legacyCode) {
        return jdbcTemplate.query(SELECT_CATEGORY + " WHERE legacy_code = ?", CATEGORY, legacyCode).stream().findFirst();
    }

    /** False when the level already has a category of this name; the unique constraint decides. */
    public boolean insertCategory(UUID tenantId, UUID id, UUID parentId, String name) {
        return jdbcTemplate.update("INSERT INTO ticket_category (tenant_id, id, parent_id, name) VALUES (?, ?, ?, ?)"
                + " ON CONFLICT (tenant_id, parent_id, name) DO NOTHING", tenantId, id, parentId, name) == 1;
    }

    /** False when another category of the level already has the new name. */
    public boolean updateCategory(UUID categoryId, UUID parentId, String name, boolean active) {
        return jdbcTemplate.update("""
                UPDATE ticket_category SET name = ?, active = ?
                WHERE id = ? AND NOT EXISTS (SELECT 1 FROM ticket_category other
                    WHERE other.id <> ? AND other.name = ? AND other.parent_id IS NOT DISTINCT FROM ?)
                """, name, active, categoryId, categoryId, name, parentId) == 1;
    }

    public boolean unitExists(UUID unitId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM society_unit WHERE id = ?", Integer.class, unitId) == 1;
    }

    /** The next number of the society's references for {@code year}, starting at 1. */
    public long nextNumber(UUID tenantId, int year) {
        return jdbcTemplate.queryForObject(NEXT_NUMBER, Long.class, tenantId, year);
    }

    public void insert(UUID tenantId, UUID id, Ticket.Report report, Instant at) {
        jdbcTemplate.update(INSERT_TICKET, id, tenantId, report.reference(), report.title(), report.description(),
                report.categoryId(), report.subcategoryId(), report.unitId(), report.locationLabel(),
                report.priority().name(), report.visibility().name(), TicketStatus.OPEN.name(),
                report.raisedByMembershipId(), Timestamp.from(at), Timestamp.from(at));
    }

    public Optional<Ticket> find(UUID ticketId) {
        return jdbcTemplate.query(SELECT + BY_ID, this::map, ticketId).stream()
                .findFirst()
                .map(ticket -> ticket.with(history(ticketId), comments(ticketId), attachments(ticketId)));
    }

    public Optional<Ticket> findForUpdate(UUID ticketId) {
        return jdbcTemplate.query(SELECT + BY_ID + " FOR UPDATE OF ticket", this::map, ticketId).stream().findFirst();
    }

    /** One page of tickets in the given statuses, oldest first, without history. */
    public List<Ticket> pageByStatus(Set<TicketStatus> statuses, int page, int size) {
        String placeholders = statuses.stream().map(status -> "?").collect(Collectors.joining(", "));
        Object[] arguments = new Object[statuses.size() + 2];
        int index = 0;
        for (TicketStatus status : statuses.stream().sorted().toList()) {
            arguments[index++] = status.name();
        }
        arguments[index++] = size + 1;
        arguments[index] = (long) page * size;
        return jdbcTemplate.query(
                SELECT + " WHERE ticket.workflow_status IN (" + placeholders + ") ORDER BY ticket.created_at, ticket.id" + PAGE,
                this::map,
                arguments);
    }

    /** One page of the member's own tickets, newest first, without history. */
    public List<Ticket> pageRaisedBy(UUID membershipId, int page, int size) {
        return jdbcTemplate.query(
                SELECT + " WHERE ticket.raised_by_membership_id = ? ORDER BY ticket.created_at DESC, ticket.id" + PAGE,
                this::map, membershipId, size + 1, (long) page * size);
    }

    /** One page of the tickets every member may read, newest first, without history. */
    public List<Ticket> pageCommunity(int page, int size) {
        return jdbcTemplate.query(
                SELECT + " WHERE ticket.visibility = 'COMMUNITY' ORDER BY ticket.created_at DESC, ticket.id" + PAGE,
                this::map, size + 1, (long) page * size);
    }

    /** Every open ticket, oldest first, for the committee handover pack. */
    public List<Ticket> allOpen() {
        return jdbcTemplate.query(SELECT + " WHERE ticket.workflow_status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS', 'PAUSED',"
                + " 'REOPENED') ORDER BY ticket.created_at, ticket.id", this::map);
    }

    /** Sets the assignee and the status that follows from it. */
    public void assign(UUID ticketId, UUID assigneeMembershipId, TicketStatus status, Instant at) {
        jdbcTemplate.update("""
                UPDATE ticket SET assignee_membership_id = ?, workflow_status = ?, updated_at = ?,
                    first_responded_at = coalesce(first_responded_at, ?), version = version + 1
                WHERE id = ?
                """, assigneeMembershipId, status.name(), Timestamp.from(at), Timestamp.from(at), ticketId);
    }

    /** {@code respondedAt} is set when the committee made the change, and kept if a response is already recorded. */
    public void changeStatus(UUID ticketId, TicketStatus status, Instant at, Instant respondedAt) {
        Timestamp time = Timestamp.from(at);
        jdbcTemplate.update(CHANGE_STATUS, status.name(), time, status == TicketStatus.RESOLVED ? time : null,
                status == TicketStatus.CLOSED ? time : null, respondedAt == null ? null : Timestamp.from(respondedAt),
                ticketId);
    }

    /** A comment touches the ticket: its version advances, and a committee comment is a first response. */
    public void touch(UUID ticketId, Instant at, Instant respondedAt) {
        jdbcTemplate.update("UPDATE ticket SET updated_at = ?, first_responded_at = coalesce(first_responded_at, ?),"
                + " version = version + 1 WHERE id = ?", Timestamp.from(at),
                respondedAt == null ? null : Timestamp.from(respondedAt), ticketId);
    }

    public void appendEvent(UUID tenantId, UUID ticketId, Ticket.Event event) {
        jdbcTemplate.update(
                """
                INSERT INTO ticket_event(tenant_id, ticket_id, workflow_action, actor_membership_id,
                                         workflow_from_status, workflow_to_status,
                                         assignee_membership_id, note, acted_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                tenantId,
                ticketId,
                event.action().name(),
                event.actorMembershipId(),
                event.fromStatus() == null ? null : event.fromStatus().name(),
                event.toStatus().name(),
                event.assigneeMembershipId(),
                event.note(),
                Timestamp.from(event.actedAt()));
    }

    public void insertComment(UUID tenantId, UUID ticketId, Ticket.Comment comment) {
        jdbcTemplate.update("INSERT INTO ticket_comment (tenant_id, id, ticket_id, author_membership_id, body, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?)", tenantId, comment.id(), ticketId, comment.authorMembershipId(),
                comment.body(), Timestamp.from(comment.createdAt()));
    }

    public void insertAttachment(UUID tenantId, UUID ticketId, UUID fileId, UUID commentId, UUID addedBy, Instant at) {
        jdbcTemplate.update("INSERT INTO ticket_attachment (tenant_id, file_id, ticket_id, comment_id,"
                + " added_by_membership_id, created_at) VALUES (?, ?, ?, ?, ?, ?)", tenantId, fileId, ticketId, commentId,
                addedBy, Timestamp.from(at));
    }

    public int attachmentCount(UUID ticketId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM ticket_attachment WHERE ticket_id = ?", Integer.class,
                ticketId);
    }

    public boolean hasAttachment(UUID ticketId, UUID fileId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM ticket_attachment WHERE ticket_id = ? AND file_id = ?",
                Integer.class, ticketId, fileId) == 1;
    }

    private List<Ticket.Event> history(UUID ticketId) {
        return jdbcTemplate.query(
                """
                SELECT coalesce(workflow_action, action) AS action, actor_membership_id,
                       coalesce(workflow_from_status, from_status) AS from_status,
                       coalesce(workflow_to_status, to_status) AS to_status, assignee_membership_id, note, acted_at
                FROM ticket_event WHERE ticket_id = ? ORDER BY id
                """,
                (rs, rowNumber) -> new Ticket.Event(
                        Ticket.Action.valueOf(rs.getString("action")),
                        rs.getObject("actor_membership_id", UUID.class),
                        rs.getString("from_status") == null ? null : TicketStatus.valueOf(rs.getString("from_status")),
                        TicketStatus.valueOf(rs.getString("to_status")),
                        rs.getObject("assignee_membership_id", UUID.class),
                        rs.getString("note"),
                        rs.getTimestamp("acted_at").toInstant()),
                ticketId);
    }

    private List<Ticket.Comment> comments(UUID ticketId) {
        return jdbcTemplate.query("SELECT id, author_membership_id, body, created_at FROM ticket_comment"
                + " WHERE ticket_id = ? ORDER BY created_at, id", (rs, row) -> new Ticket.Comment(
                rs.getObject("id", UUID.class), rs.getObject("author_membership_id", UUID.class), rs.getString("body"),
                rs.getTimestamp("created_at").toInstant()), ticketId);
    }

    private List<Ticket.Attachment> attachments(UUID ticketId) {
        return jdbcTemplate.query("SELECT file_id, comment_id, added_by_membership_id, created_at FROM ticket_attachment"
                + " WHERE ticket_id = ? ORDER BY created_at, file_id", (rs, row) -> new Ticket.Attachment(
                rs.getObject("file_id", UUID.class), rs.getObject("comment_id", UUID.class),
                rs.getObject("added_by_membership_id", UUID.class), rs.getTimestamp("created_at").toInstant()), ticketId);
    }

    private Ticket map(ResultSet rs, int rowNumber) throws SQLException {
        Ticket.Report report = new Ticket.Report(
                rs.getString("reference"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getObject("category_id", UUID.class),
                rs.getString("category_name"),
                rs.getObject("subcategory_id", UUID.class),
                rs.getString("subcategory_name"),
                rs.getObject("unit_id", UUID.class),
                rs.getString("location_label"),
                TicketPriority.valueOf(rs.getString("priority")),
                TicketVisibility.valueOf(rs.getString("visibility")),
                rs.getObject("raised_by_membership_id", UUID.class));
        Ticket.Times times = new Ticket.Times(
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                instant(rs, "first_response_due_at"),
                instant(rs, "resolution_due_at"),
                instant(rs, "first_responded_at"),
                rs.getObject("sla_rule_version", Long.class),
                instant(rs, "resolved_at"),
                instant(rs, "closed_at"));
        return new Ticket(
                rs.getObject("id", UUID.class),
                report,
                TicketStatus.valueOf(rs.getString("status")),
                rs.getLong("version"),
                rs.getObject("assignee_membership_id", UUID.class),
                times,
                List.of(),
                List.of(),
                List.of());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
