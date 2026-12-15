package com.societix.governance.api;

import com.societix.governance.domain.Ticket;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A ticket. Lists leave out the description and history; reading one ticket includes them. */
public record TicketResponse(
        UUID id,
        String title,
        String description,
        String category,
        String status,
        UUID raisedByMembershipId,
        UUID assigneeMembershipId,
        Instant createdAt,
        Instant updatedAt,
        Instant resolvedAt,
        Instant closedAt,
        List<Event> history) {

    public record Event(
            String action,
            UUID actorMembershipId,
            String fromStatus,
            String toStatus,
            UUID assigneeMembershipId,
            String note,
            Instant actedAt) {}

    static TicketResponse detail(Ticket ticket) {
        return of(ticket, ticket.description(), ticket.history().stream()
                .map(event -> new Event(
                        event.action().name(),
                        event.actorMembershipId(),
                        event.fromStatus() == null ? null : event.fromStatus().name(),
                        event.toStatus().name(),
                        event.assigneeMembershipId(),
                        event.note(),
                        event.actedAt()))
                .toList());
    }

    static TicketResponse summary(Ticket ticket) {
        return of(ticket, null, null);
    }

    private static TicketResponse of(Ticket ticket, String description, List<Event> history) {
        return new TicketResponse(
                ticket.id(),
                ticket.title(),
                description,
                ticket.category().name(),
                ticket.status().name(),
                ticket.raisedByMembershipId(),
                ticket.assigneeMembershipId(),
                ticket.createdAt(),
                ticket.updatedAt(),
                ticket.resolvedAt(),
                ticket.closedAt(),
                history);
    }
}
