package com.societix.governance.data;

import com.societix.governance.domain.Ticket;
import com.societix.governance.domain.TicketCategory;
import com.societix.governance.domain.TicketStatus;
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
import org.springframework.stereotype.Repository;

/** Tickets and their append-only event history. */
@Repository
public class TicketRepository {

    private static final String SELECT = """
            SELECT id, title, description, category, status, raised_by_membership_id, assignee_membership_id,
                   created_at, updated_at, resolved_at, closed_at
            FROM ticket
            """;

    private final JdbcTemplate jdbcTemplate;

    public TicketRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(UUID tenantId, Ticket ticket) {
        jdbcTemplate.update(
                """
                INSERT INTO ticket(id, tenant_id, title, description, category, status, raised_by_membership_id,
                                   created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                ticket.id(),
                tenantId,
                ticket.title(),
                ticket.description(),
                ticket.category().name(),
                ticket.status().name(),
                ticket.raisedByMembershipId(),
                Timestamp.from(ticket.createdAt()),
                Timestamp.from(ticket.updatedAt()));
    }

    public Optional<Ticket> find(UUID ticketId) {
        return jdbcTemplate.query(SELECT + " WHERE id = ?", this::map, ticketId).stream()
                .findFirst()
                .map(this::withHistory);
    }

    public Optional<Ticket> findForUpdate(UUID ticketId) {
        return jdbcTemplate.query(SELECT + " WHERE id = ? FOR UPDATE", this::map, ticketId).stream().findFirst();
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
                SELECT + " WHERE status IN (" + placeholders + ") ORDER BY created_at, id LIMIT ? OFFSET ?",
                this::map,
                arguments);
    }

    /** One page of the member's own tickets, newest first, without history. */
    public List<Ticket> pageRaisedBy(UUID membershipId, int page, int size) {
        return jdbcTemplate.query(
                SELECT + " WHERE raised_by_membership_id = ? ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
                this::map,
                membershipId,
                size + 1,
                (long) page * size);
    }

    /** Every open ticket, oldest first, for the committee handover pack. */
    public List<Ticket> allOpen() {
        return jdbcTemplate.query(
                SELECT + " WHERE status IN ('OPEN', 'IN_PROGRESS') ORDER BY created_at, id", this::map);
    }

    public void assign(UUID ticketId, UUID assigneeMembershipId, Instant at) {
        jdbcTemplate.update(
                "UPDATE ticket SET assignee_membership_id = ?, updated_at = ? WHERE id = ?",
                assigneeMembershipId,
                Timestamp.from(at),
                ticketId);
    }

    /** Moves the ticket; a resolution keeps its time if the ticket is later reopened or closed. */
    public void changeStatus(UUID ticketId, TicketStatus status, Instant at) {
        Timestamp time = Timestamp.from(at);
        jdbcTemplate.update(
                """
                UPDATE ticket
                SET status = ?, updated_at = ?, resolved_at = coalesce(?, resolved_at), closed_at = ?
                WHERE id = ?
                """,
                status.name(),
                time,
                status == TicketStatus.RESOLVED ? time : null,
                status == TicketStatus.CLOSED ? time : null,
                ticketId);
    }

    public void appendEvent(UUID tenantId, UUID ticketId, Ticket.Event event) {
        jdbcTemplate.update(
                """
                INSERT INTO ticket_event(tenant_id, ticket_id, action, actor_membership_id, from_status, to_status,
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

    private Ticket withHistory(Ticket ticket) {
        List<Ticket.Event> history = jdbcTemplate.query(
                """
                SELECT action, actor_membership_id, from_status, to_status, assignee_membership_id, note, acted_at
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
                ticket.id());
        return new Ticket(
                ticket.id(),
                ticket.title(),
                ticket.description(),
                ticket.category(),
                ticket.status(),
                ticket.raisedByMembershipId(),
                ticket.assigneeMembershipId(),
                ticket.createdAt(),
                ticket.updatedAt(),
                ticket.resolvedAt(),
                ticket.closedAt(),
                history);
    }

    private Ticket map(ResultSet rs, int rowNumber) throws SQLException {
        return new Ticket(
                rs.getObject("id", UUID.class),
                rs.getString("title"),
                rs.getString("description"),
                TicketCategory.valueOf(rs.getString("category")),
                TicketStatus.valueOf(rs.getString("status")),
                rs.getObject("raised_by_membership_id", UUID.class),
                rs.getObject("assignee_membership_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                instant(rs, "resolved_at"),
                instant(rs, "closed_at"),
                List.of());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
