package com.societix.helpdesk.internal;

import com.societix.helpdesk.data.TicketRepository;
import com.societix.helpdesk.domain.HelpdeskException;
import com.societix.helpdesk.domain.Ticket;
import com.societix.helpdesk.domain.TicketCategory;
import com.societix.helpdesk.domain.TicketStatus;
import com.societix.helpdesk.raising.TicketRaising;
import com.societix.helpdesk.tickets.OpenTicket;
import com.societix.helpdesk.tickets.OpenTickets;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resident and committee tickets, owned by the helpdesk module (HD-01); the handover pack reads the open
 * ones through {@link OpenTickets}.
 *
 * <p>Any approved member can raise a ticket and read their own; committee members assign and move
 * tickets through {@link TicketStatus}. Other modules raise a ticket for a member through
 * {@link TicketRaising}, such as a copilot ticket draft the member confirmed. Every change appends to {@code ticket_event} and writes a
 * {@code helpdesk.ticket.*} outbox event in the same transaction. Ticket text is never logged or
 * put in events.
 */
@Service
public class TicketService implements OpenTickets, TicketRaising {

    private final TenantSql tenantSql;
    private final TicketRepository tickets;
    private final MembershipAccess memberships;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public TicketService(
            TenantSql tenantSql,
            TicketRepository tickets,
            MembershipAccess memberships,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.tickets = tickets;
        this.memberships = memberships;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    @Transactional
    public Ticket raise(UUID societyId, UUID userId, String title, String description, TicketCategory category) {
        tenantSql.setTenant(societyId);
        UUID reporter = membership(societyId, userId);
        Instant now = Instant.now();
        Ticket ticket = new Ticket(
                UUID.randomUUID(),
                title.trim(),
                description.trim(),
                category,
                TicketStatus.OPEN,
                reporter,
                null,
                now,
                now,
                null,
                null,
                List.of());
        tickets.insert(societyId, ticket);
        tickets.appendEvent(
                societyId,
                ticket.id(),
                new Ticket.Event(Ticket.Action.RAISED, reporter, null, TicketStatus.OPEN, null, null, now));
        outbox.append(new OutboxEvent(societyId, "helpdesk.ticket.raised", event(ticket.id(), TicketStatus.OPEN)
                .put("category", category.name())));
        return require(ticket.id());
    }

    @Override
    public List<String> categories() {
        return Arrays.stream(TicketCategory.values()).map(Enum::name).toList();
    }

    /** Raises a ticket in the caller's transaction, for a draft the member confirmed in another module. */
    @Override
    @Transactional
    public UUID raise(UUID societyId, UUID userId, String title, String description, String category) {
        TicketCategory parsed = Arrays.stream(TicketCategory.values())
                .filter(value -> value.name().equals(category))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown ticket category"));
        if (title == null || title.isBlank() || title.strip().length() > MAX_TITLE_LENGTH
                || description == null || description.isBlank() || description.strip().length() > MAX_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException("A ticket needs a title of up to " + MAX_TITLE_LENGTH
                    + " characters and a description of up to " + MAX_DESCRIPTION_LENGTH);
        }
        return raise(societyId, userId, title, description, parsed).id();
    }

    /**
     * Reads one ticket. The reporter and committee readers see it; anyone else gets 404 so ticket ids
     * reveal nothing.
     */
    @Transactional(readOnly = true)
    public Ticket get(UUID societyId, UUID userId, UUID ticketId, boolean committeeReader) {
        tenantSql.setTenant(societyId);
        UUID reader = membership(societyId, userId);
        Ticket ticket = require(ticketId);
        if (!committeeReader && !ticket.raisedByMembershipId().equals(reader)) {
            throw HelpdeskException.notFound("Ticket was not found");
        }
        return ticket;
    }

    @Transactional(readOnly = true)
    public List<Ticket> pageByStatus(UUID societyId, Set<TicketStatus> statuses, int page, int size) {
        tenantSql.setTenant(societyId);
        return tickets.pageByStatus(statuses.isEmpty() ? TicketStatus.OPEN_STATUSES : statuses, page, size);
    }

    @Transactional(readOnly = true)
    public List<Ticket> pageMine(UUID societyId, UUID userId, int page, int size) {
        tenantSql.setTenant(societyId);
        return tickets.pageRaisedBy(membership(societyId, userId), page, size);
    }

    /** Assigns a ticket to a current committee member. Assigning the same member again is a no-op. */
    @Transactional
    public Ticket assign(UUID societyId, UUID userId, UUID ticketId, UUID assigneeMembershipId) {
        tenantSql.setTenant(societyId);
        UUID assigner = membership(societyId, userId);
        Ticket current = tickets.findForUpdate(ticketId).orElseThrow(() -> HelpdeskException.notFound("Ticket was not found"));
        if (current.status() == TicketStatus.CLOSED) {
            throw HelpdeskException.conflict("A closed ticket cannot be reassigned");
        }
        if (assigneeMembershipId.equals(current.assigneeMembershipId())) {
            return require(ticketId);
        }
        if (!memberships.currentCommitteeRoles(societyId).containsKey(assigneeMembershipId)) {
            throw HelpdeskException.invalid("Tickets can only be assigned to a current committee member");
        }
        Instant now = Instant.now();
        tickets.assign(ticketId, assigneeMembershipId, now);
        tickets.appendEvent(
                societyId,
                ticketId,
                new Ticket.Event(
                        Ticket.Action.ASSIGNED, assigner, current.status(), current.status(), assigneeMembershipId, null, now));
        outbox.append(new OutboxEvent(societyId, "helpdesk.ticket.assigned", event(ticketId, current.status())
                .put("assigneeMembershipId", assigneeMembershipId.toString())));
        return require(ticketId);
    }

    /** Moves a ticket along its workflow. Asking for the status it already has is a no-op. */
    @Transactional
    public Ticket changeStatus(UUID societyId, UUID userId, UUID ticketId, TicketStatus next, String note) {
        tenantSql.setTenant(societyId);
        UUID changer = membership(societyId, userId);
        Ticket current = tickets.findForUpdate(ticketId).orElseThrow(() -> HelpdeskException.notFound("Ticket was not found"));
        if (current.status() == next) {
            return require(ticketId);
        }
        if (!current.status().canMoveTo(next)) {
            throw HelpdeskException.conflict(
                    "A " + current.status() + " ticket cannot move to " + next);
        }
        Instant now = Instant.now();
        tickets.changeStatus(ticketId, next, now);
        tickets.appendEvent(
                societyId,
                ticketId,
                new Ticket.Event(
                        Ticket.Action.STATUS_CHANGED,
                        changer,
                        current.status(),
                        next,
                        current.assigneeMembershipId(),
                        note == null || note.isBlank() ? null : note.trim(),
                        now));
        outbox.append(new OutboxEvent(societyId, "helpdesk.ticket.status-changed", event(ticketId, next)
                .put("fromStatus", current.status().name())));
        return require(ticketId);
    }

    /** Every open ticket, for the committee handover pack, in the caller's transaction. */
    @Override
    public List<OpenTicket> allOpen() {
        return tickets.allOpen().stream()
                .map(ticket -> new OpenTicket(
                        ticket.id(),
                        ticket.title(),
                        ticket.category().name(),
                        ticket.status().name(),
                        ticket.raisedByMembershipId(),
                        ticket.assigneeMembershipId(),
                        ticket.createdAt(),
                        ticket.updatedAt()))
                .toList();
    }

    /** The caller's approved membership in the society; a caller without one is refused. */
    private UUID membership(UUID societyId, UUID userId) {
        return memberships.approvedMembershipOf(societyId, userId)
                .orElseThrow(() -> HelpdeskException.forbidden("An approved society membership is required"));
    }

    private Ticket require(UUID ticketId) {
        return tickets.find(ticketId).orElseThrow(() -> HelpdeskException.notFound("Ticket was not found"));
    }

    private ObjectNode event(UUID ticketId, TicketStatus status) {
        return jsonMapper.createObjectNode().put("ticketId", ticketId.toString()).put("status", status.name());
    }
}
