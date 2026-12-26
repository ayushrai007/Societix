package com.societix.helpdesk.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A resident or committee ticket, with its append-only history, comments and attachments. */
public record Ticket(
        UUID id,
        Report report,
        TicketStatus status,
        long version,
        UUID assigneeMembershipId,
        Times times,
        List<Event> history,
        List<Comment> comments,
        List<Attachment> attachments) {

    public Ticket {
        history = List.copyOf(history);
        comments = List.copyOf(comments);
        attachments = List.copyOf(attachments);
    }

    /** What the reporter said and where; fixed once the ticket is raised. */
    public record Report(
            String reference,
            String title,
            String description,
            UUID categoryId,
            String categoryName,
            UUID subcategoryId,
            String subcategoryName,
            UUID unitId,
            String locationLabel,
            TicketPriority priority,
            TicketVisibility visibility,
            UUID raisedByMembershipId) {}

    /** The due times and the SLA rule version come from SOC-222 and are empty until it ships. */
    public record Times(
            Instant createdAt,
            Instant updatedAt,
            Instant firstResponseDueAt,
            Instant resolutionDueAt,
            Instant firstRespondedAt,
            Long slaRuleVersion,
            Instant resolvedAt,
            Instant closedAt) {}

    public enum Action {
        RAISED,
        ASSIGNED,
        STATUS_CHANGED,
        COMMENTED,
        REOPENED
    }

    public record Event(
            Action action,
            UUID actorMembershipId,
            TicketStatus fromStatus,
            TicketStatus toStatus,
            UUID assigneeMembershipId,
            String note,
            Instant actedAt) {}

    public record Comment(UUID id, UUID authorMembershipId, String body, Instant createdAt) {}

    /** {@code commentId} is null for a file attached when the ticket was raised. */
    public record Attachment(UUID fileId, UUID commentId, UUID addedByMembershipId, Instant createdAt) {}

    public Ticket with(List<Event> events, List<Comment> said, List<Attachment> files) {
        return new Ticket(id, report, status, version, assigneeMembershipId, times, events, said, files);
    }
}
