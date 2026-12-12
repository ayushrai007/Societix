package com.societix.governance.internal;

import com.societix.governance.data.TicketRepository;
import com.societix.governance.domain.GovernanceException;
import com.societix.governance.domain.Ticket;
import com.societix.governance.domain.TicketCategory;
import com.societix.governance.domain.TicketStatus;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resident and committee tickets (SOC-164): the open items a committee hands over.
 *
 * <p>Any approved member can raise a ticket and read their own; committee members assign and move
 * tickets through {@link TicketStatus}. Every change appends to {@code ticket_event} and writes a
 * {@code governance.ticket.*} outbox event in the same transaction. Ticket text is never logged or
 * put in events.
 */
@Service
public class TicketService {

    private final TenantSql tenantSql;
    private final TicketRepository tickets;
    private final MembershipAccess memberships;
    private final GovernanceActor actor;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public TicketService(
            TenantSql tenantSql,
            TicketRepository tickets,
            MembershipAccess memberships,
            GovernanceActor actor,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.tickets = tickets;
        this.memberships = memberships;
        this.actor = actor;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    @Transactional
    public Ticket raise(UUID societyId, UUID userId, String title, String description, TicketCategory category) {
        tenantSql.setTenant(societyId);
        UUID reporter = actor.membership(societyId, userId);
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
        outbox.append(new OutboxEvent(societyId, "governance.ticket.raised", event(ticket.id(), TicketStatus.OPEN)
                .put("category", category.name())));
        return require(ticket.id());
    }

    /**
     * Reads one ticket. The reporter and committee readers see it; anyone else gets 404 so ticket ids
     * reveal nothing.
     */
    @Transactional(readOnly = true)
    public Ticket get(UUID societyId, UUID userId, UUID ticketId, boolean committeeReader) {
        tenantSql.setTenant(societyId);
        UUID reader = actor.membership(societyId, userId);
        Ticket ticket = require(ticketId);
        if (!committeeReader && !ticket.raisedByMembershipId().equals(reader)) {
            throw GovernanceException.notFound("Ticket was not found");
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
        return tickets.pageRaisedBy(actor.membership(societyId, userId), page, size);
    }

    /** Assigns a ticket to a current committee member. Assigning the same member again is a no-op. */
    @Transactional
    public Ticket assign(UUID societyId, UUID userId, UUID ticketId, UUID assigneeMembershipId) {
        tenantSql.setTenant(societyId);
        UUID assigner = actor.membership(societyId, userId);
        Ticket current = tickets.findForUpdate(ticketId).orElseThrow(() -> GovernanceException.notFound("Ticket was not found"));
        if (current.status() == TicketStatus.CLOSED) {
            throw GovernanceException.conflict("A closed ticket cannot be reassigned");
        }
        if (assigneeMembershipId.equals(current.assigneeMembershipId())) {
            return require(ticketId);
        }
        if (!memberships.currentCommitteeRoles(societyId).containsKey(assigneeMembershipId)) {
            throw GovernanceException.invalid("Tickets can only be assigned to a current committee member");
        }
        Instant now = Instant.now();
        tickets.assign(ticketId, assigneeMembershipId, now);
        tickets.appendEvent(
                societyId,
                ticketId,
                new Ticket.Event(
                        Ticket.Action.ASSIGNED, assigner, current.status(), current.status(), assigneeMembershipId, null, now));
        outbox.append(new OutboxEvent(societyId, "governance.ticket.assigned", event(ticketId, current.status())
                .put("assigneeMembershipId", assigneeMembershipId.toString())));
        return require(ticketId);
    }

    /** Moves a ticket along its workflow. Asking for the status it already has is a no-op. */
    @Transactional
    public Ticket changeStatus(UUID societyId, UUID userId, UUID ticketId, TicketStatus next, String note) {
        tenantSql.setTenant(societyId);
        UUID changer = actor.membership(societyId, userId);
        Ticket current = tickets.findForUpdate(ticketId).orElseThrow(() -> GovernanceException.notFound("Ticket was not found"));
        if (current.status() == next) {
            return require(ticketId);
        }
        if (!current.status().canMoveTo(next)) {
            throw GovernanceException.conflict(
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
        outbox.append(new OutboxEvent(societyId, "governance.ticket.status-changed", event(ticketId, next)
                .put("fromStatus", current.status().name())));
        return require(ticketId);
    }

    /** Every open ticket, for the committee handover pack, in the caller's transaction. */
    List<Ticket> allOpen() {
        return tickets.allOpen();
    }

    private Ticket require(UUID ticketId) {
        return tickets.find(ticketId).orElseThrow(() -> GovernanceException.notFound("Ticket was not found"));
    }

    private ObjectNode event(UUID ticketId, TicketStatus status) {
        return jsonMapper.createObjectNode().put("ticketId", ticketId.toString()).put("status", status.name());
    }
}
