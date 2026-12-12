package com.societix.governance.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A resident or committee ticket, with its append-only history. */
public record Ticket(
        UUID id,
        String title,
        String description,
        TicketCategory category,
        TicketStatus status,
        UUID raisedByMembershipId,
        UUID assigneeMembershipId,
        Instant createdAt,
        Instant updatedAt,
        Instant resolvedAt,
        Instant closedAt,
        List<Event> history) {

    public Ticket {
        history = List.copyOf(history);
    }

    public enum Action {
        RAISED,
        ASSIGNED,
        STATUS_CHANGED
    }

    public record Event(
            Action action,
            UUID actorMembershipId,
            TicketStatus fromStatus,
            TicketStatus toStatus,
            UUID assigneeMembershipId,
            String note,
            Instant actedAt) {}
}
