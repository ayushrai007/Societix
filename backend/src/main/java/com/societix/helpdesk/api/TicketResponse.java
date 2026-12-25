package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.Ticket;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A ticket. Lists leave out the description, history, comments and attachments; reading one ticket
 * includes them. The due times stay empty until the SLA policy of SOC-222 fills them.
 */
public record TicketResponse(
        UUID id,
        String reference,
        String title,
        String description,
        String category,
        UUID categoryId,
        String subcategory,
        UUID subcategoryId,
        UUID unitId,
        String locationLabel,
        String priority,
        String visibility,
        String status,
        long version,
        UUID raisedByMembershipId,
        UUID assigneeMembershipId,
        Instant createdAt,
        Instant updatedAt,
        Instant firstResponseDueAt,
        Instant resolutionDueAt,
        Instant firstRespondedAt,
        Instant resolvedAt,
        Instant closedAt,
        List<Event> history,
        List<Comment> comments,
        List<Attachment> attachments) {

    public record Event(
            String action,
            UUID actorMembershipId,
            String fromStatus,
            String toStatus,
            UUID assigneeMembershipId,
            String note,
            Instant actedAt) {}

    public record Comment(UUID id, UUID authorMembershipId, String body, Instant createdAt) {}

    public record Attachment(UUID fileId, UUID commentId, UUID addedByMembershipId, Instant createdAt) {}

    static TicketResponse detail(Ticket ticket) {
        return of(
                ticket,
                ticket.report().description(),
                ticket.history().stream()
                        .map(event -> new Event(
                                event.action().name(),
                                event.actorMembershipId(),
                                event.fromStatus() == null ? null : event.fromStatus().name(),
                                event.toStatus().name(),
                                event.assigneeMembershipId(),
                                event.note(),
                                event.actedAt()))
                        .toList(),
                ticket.comments().stream()
                        .map(comment -> new Comment(
                                comment.id(), comment.authorMembershipId(), comment.body(), comment.createdAt()))
                        .toList(),
                ticket.attachments().stream()
                        .map(file -> new Attachment(
                                file.fileId(), file.commentId(), file.addedByMembershipId(), file.createdAt()))
                        .toList());
    }

    static TicketResponse summary(Ticket ticket) {
        return of(ticket, null, null, null, null);
    }

    private static TicketResponse of(
            Ticket ticket, String description, List<Event> history, List<Comment> comments, List<Attachment> attachments) {
        Ticket.Report report = ticket.report();
        Ticket.Times times = ticket.times();
        return new TicketResponse(
                ticket.id(),
                report.reference(),
                report.title(),
                description,
                report.categoryName(),
                report.categoryId(),
                report.subcategoryName(),
                report.subcategoryId(),
                report.unitId(),
                report.locationLabel(),
                report.priority().name(),
                report.visibility().name(),
                ticket.status().name(),
                ticket.version(),
                report.raisedByMembershipId(),
                ticket.assigneeMembershipId(),
                times.createdAt(),
                times.updatedAt(),
                times.firstResponseDueAt(),
                times.resolutionDueAt(),
                times.firstRespondedAt(),
                times.resolvedAt(),
                times.closedAt(),
                history,
                comments,
                attachments);
    }
}
