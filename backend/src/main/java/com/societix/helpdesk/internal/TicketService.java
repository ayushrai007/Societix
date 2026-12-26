package com.societix.helpdesk.internal;

import com.societix.helpdesk.data.TicketRepository;
import com.societix.helpdesk.domain.Category;
import com.societix.helpdesk.domain.HelpdeskException;
import com.societix.helpdesk.domain.Ticket;
import com.societix.helpdesk.domain.TicketPriority;
import com.societix.helpdesk.domain.TicketStatus;
import com.societix.helpdesk.domain.TicketVisibility;
import com.societix.helpdesk.tickets.OpenTicket;
import com.societix.helpdesk.tickets.OpenTickets;
import com.societix.platform.authorization.UnitAccessPolicy;
import com.societix.platform.authorization.UnitPurpose;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.settings.SettingKey;
import com.societix.platform.settings.SocietySettings;
import com.societix.platform.web.StaleVersionException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Resident and committee tickets, owned by the helpdesk module (HD-01, HD-02); the handover pack reads
 * the open ones through {@link OpenTickets}.
 *
 * <p>An approved member raises a ticket for a unit they may raise tickets for, or for a common area,
 * and reads their own. The committee assigns tickets and moves them through {@link TicketStatus}.
 * The reporter and the committee comment, and the reporter may reopen a closed ticket for a while.
 * Every change appends to {@code ticket_event} and writes a {@code helpdesk.ticket.*} outbox event in
 * the same transaction. Ticket text is never logged or put in events.
 */
@Service
public class TicketService implements OpenTickets {

    /** The most files one ticket can hold, counting those added with comments. */
    static final int MAX_ATTACHMENTS = 10;
    private static final String NOT_FOUND = "Ticket was not found";
    private static final String OWNER_TYPE = "ticket";

    private final TenantSql tenantSql;
    private final TicketRepository tickets;
    private final TicketCategories categories;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final MembershipAccess memberships;
    private final UnitAccessPolicy units;
    private final SocietySettings settings;
    private final StoredFiles files;

    public TicketService(
            TenantSql tenantSql,
            TicketRepository tickets,
            TicketCategories categories,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            MembershipAccess memberships,
            UnitAccessPolicy units,
            SocietySettings settings,
            StoredFiles files) {
        this.tenantSql = tenantSql;
        this.tickets = tickets;
        this.categories = categories;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
        this.memberships = memberships;
        this.units = units;
        this.settings = settings;
        this.files = files;
    }

    /** What a member says when raising a ticket. {@code categoryName} is used when no id is given. */
    public record NewTicket(
            String title,
            String description,
            UUID categoryId,
            String categoryName,
            UUID subcategoryId,
            UUID unitId,
            String locationLabel,
            TicketPriority priority,
            TicketVisibility visibility,
            List<UUID> attachmentFileIds) {}

    @Transactional
    public Ticket raise(UUID societyId, UUID userId, boolean committee, NewTicket request) {
        tenantSql.setTenant(societyId);
        UUID reporter = membership(societyId, userId);
        String location = text(request.locationLabel());
        TicketVisibility visibility = request.visibility() == null ? TicketVisibility.PRIVATE : request.visibility();
        requirePlace(societyId, reporter, committee, request.unitId(), location, visibility);
        Category category = categories.forNewTicket(societyId, request.categoryId(), request.categoryName());
        Category subcategory = categories.subcategoryOf(category, request.subcategoryId());
        Instant now = Instant.now();
        UUID id = UUID.randomUUID();
        Ticket.Report report = new Ticket.Report(
                reference(societyId),
                request.title().trim(),
                request.description().trim(),
                category.id(),
                category.name(),
                subcategory == null ? null : subcategory.id(),
                subcategory == null ? null : subcategory.name(),
                request.unitId(),
                location,
                request.priority() == null ? TicketPriority.MEDIUM : request.priority(),
                visibility,
                reporter);
        tickets.insert(societyId, id, report, now);
        tickets.appendEvent(
                societyId, id, new Ticket.Event(Ticket.Action.RAISED, reporter, null, TicketStatus.OPEN, null, null, now));
        attach(societyId, id, null, reporter, request.attachmentFileIds(), now);
        outbox.append(new OutboxEvent(societyId, "helpdesk.ticket.raised", event(id, TicketStatus.OPEN)
                .put("category", category.name())
                .put("categoryId", category.id().toString())
                .put("priority", report.priority().name())));
        return require(id);
    }

    /**
     * Reads one ticket. The reporter and committee readers see it, and every member sees a COMMUNITY
     * ticket; anyone else gets 404 so ticket ids reveal nothing.
     */
    @Transactional(readOnly = true)
    public Ticket get(UUID societyId, UUID userId, UUID ticketId, boolean committeeReader) {
        tenantSql.setTenant(societyId);
        return readable(membership(societyId, userId), require(ticketId), committeeReader);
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

    /** The tickets every approved member may read. */
    @Transactional(readOnly = true)
    public List<Ticket> pageCommunity(UUID societyId, UUID userId, int page, int size) {
        tenantSql.setTenant(societyId);
        membership(societyId, userId);
        return tickets.pageCommunity(page, size);
    }

    /**
     * Assigns a ticket to a current committee member. An OPEN or REOPENED ticket becomes ASSIGNED.
     * Assigning the same member again is a no-op.
     */
    @Transactional
    public Ticket assign(UUID societyId, UUID userId, UUID ticketId, UUID assigneeMembershipId) {
        tenantSql.setTenant(societyId);
        UUID assigner = membership(societyId, userId);
        Ticket current = locked(ticketId);
        if (current.status() == TicketStatus.CLOSED) {
            throw HelpdeskException.conflict("A closed ticket cannot be reassigned");
        }
        if (assigneeMembershipId.equals(current.assigneeMembershipId())) {
            return require(ticketId);
        }
        if (!memberships.currentCommitteeRoles(societyId).containsKey(assigneeMembershipId)) {
            throw HelpdeskException.invalid("Tickets can only be assigned to a current committee member");
        }
        TicketStatus next = current.status() == TicketStatus.OPEN || current.status() == TicketStatus.REOPENED
                ? TicketStatus.ASSIGNED
                : current.status();
        Instant now = Instant.now();
        tickets.assign(ticketId, assigneeMembershipId, next, now);
        tickets.appendEvent(
                societyId,
                ticketId,
                new Ticket.Event(Ticket.Action.ASSIGNED, assigner, current.status(), next, assigneeMembershipId, null, now));
        outbox.append(new OutboxEvent(societyId, "helpdesk.ticket.assigned", event(ticketId, next)
                .put("assigneeMembershipId", assigneeMembershipId.toString())));
        return require(ticketId);
    }

    /**
     * Moves a ticket along its workflow. Asking for the status it already has is a no-op. With
     * {@code expectedVersion}, the move is refused when the ticket has changed since that version.
     */
    @Transactional
    public Ticket changeStatus(
            UUID societyId, UUID userId, UUID ticketId, TicketStatus next, String note, Long expectedVersion) {
        tenantSql.setTenant(societyId);
        UUID changer = membership(societyId, userId);
        Ticket current = locked(ticketId);
        if (current.status() == next) {
            return require(ticketId);
        }
        if (expectedVersion != null && expectedVersion != current.version()) {
            throw new StaleVersionException(OWNER_TYPE, current.version());
        }
        if (next == TicketStatus.ASSIGNED || next == TicketStatus.REOPENED) {
            throw HelpdeskException.invalid(next == TicketStatus.ASSIGNED
                    ? "A ticket becomes ASSIGNED when it is given an assignee"
                    : "Only its reporter reopens a closed ticket, with the reopen command");
        }
        if (!current.status().canMoveTo(next)) {
            throw HelpdeskException.conflict("A " + current.status() + " ticket cannot move to " + next);
        }
        Instant now = Instant.now();
        tickets.changeStatus(ticketId, next, now, now);
        tickets.appendEvent(
                societyId,
                ticketId,
                new Ticket.Event(
                        Ticket.Action.STATUS_CHANGED, changer, current.status(), next, current.assigneeMembershipId(),
                        text(note), now));
        outbox.append(new OutboxEvent(societyId, "helpdesk.ticket.status-changed", event(ticketId, next)
                .put("fromStatus", current.status().name())));
        return require(ticketId);
    }

    /**
     * The reporter or the committee adds a comment, with photos if any. A committee comment counts as
     * the first response. A closed ticket takes no comments; its reporter reopens it instead.
     */
    @Transactional
    public Ticket comment(
            UUID societyId, UUID userId, UUID ticketId, boolean committee, String body, List<UUID> attachmentFileIds) {
        tenantSql.setTenant(societyId);
        UUID author = membership(societyId, userId);
        Ticket current = locked(ticketId);
        if (!committee && !current.report().raisedByMembershipId().equals(author)) {
            throw HelpdeskException.notFound(NOT_FOUND);
        }
        if (current.status() == TicketStatus.CLOSED) {
            throw HelpdeskException.conflict("A closed ticket takes no comments; its reporter can reopen it");
        }
        Instant now = Instant.now();
        UUID commentId = UUID.randomUUID();
        tickets.insertComment(societyId, ticketId, new Ticket.Comment(commentId, author, body.trim(), now));
        attach(societyId, ticketId, commentId, author, attachmentFileIds, now);
        tickets.touch(ticketId, now, committee ? now : null);
        tickets.appendEvent(
                societyId,
                ticketId,
                new Ticket.Event(
                        Ticket.Action.COMMENTED, author, current.status(), current.status(),
                        current.assigneeMembershipId(), null, now));
        outbox.append(new OutboxEvent(societyId, "helpdesk.ticket.commented", event(ticketId, current.status())
                .put("commentId", commentId.toString())));
        return require(ticketId);
    }

    /**
     * The reporter reopens a closed ticket within the society's reopen window, giving a reason. The
     * history is kept and gains a REOPENED entry. Reopening a ticket that is already reopened is a no-op.
     */
    @Transactional
    public Ticket reopen(UUID societyId, UUID userId, UUID ticketId, String reason) {
        tenantSql.setTenant(societyId);
        UUID reporter = membership(societyId, userId);
        Ticket current = locked(ticketId);
        if (!current.report().raisedByMembershipId().equals(reporter)) {
            throw HelpdeskException.notFound(NOT_FOUND);
        }
        if (current.status() == TicketStatus.REOPENED) {
            return require(ticketId);
        }
        if (current.status() != TicketStatus.CLOSED) {
            throw HelpdeskException.conflict("Only a closed ticket can be reopened");
        }
        Instant now = Instant.now();
        int days = settings.current(societyId, SettingKey.HELPDESK_REOPEN_WINDOW_DAYS).value().intValue();
        if (!now.isBefore(current.times().closedAt().plus(Duration.ofDays(days)))) {
            throw HelpdeskException.conflict(days == 0
                    ? "This society does not allow a closed ticket to be reopened"
                    : "A ticket can be reopened within " + days + " days of being closed");
        }
        tickets.changeStatus(ticketId, TicketStatus.REOPENED, now, null);
        tickets.appendEvent(
                societyId,
                ticketId,
                new Ticket.Event(
                        Ticket.Action.REOPENED, reporter, TicketStatus.CLOSED, TicketStatus.REOPENED,
                        current.assigneeMembershipId(), reason.trim(), now));
        outbox.append(new OutboxEvent(societyId, "helpdesk.ticket.reopened", event(ticketId, TicketStatus.REOPENED)));
        return require(ticketId);
    }

    /** A short-lived download link for a file of a ticket the caller may read. The grant is logged. */
    @Transactional
    public StoredFiles.DownloadGrant attachment(
            UUID societyId, UUID userId, UUID ticketId, UUID fileId, boolean committeeReader) {
        tenantSql.setTenant(societyId);
        readable(membership(societyId, userId), require(ticketId), committeeReader);
        if (!tickets.hasAttachment(ticketId, fileId)) {
            throw HelpdeskException.notFound("Attachment was not found");
        }
        return files.grant(societyId, fileId, new StoredFiles.OwnerRecord(OWNER_TYPE, ticketId));
    }

    /** Every open ticket, for the committee handover pack, in the caller's transaction. */
    @Override
    public List<OpenTicket> allOpen() {
        return tickets.allOpen().stream()
                .map(ticket -> new OpenTicket(
                        ticket.id(),
                        ticket.report().title(),
                        ticket.report().categoryName(),
                        ticket.status().name(),
                        ticket.report().raisedByMembershipId(),
                        ticket.assigneeMembershipId(),
                        ticket.times().createdAt(),
                        ticket.times().updatedAt()))
                .toList();
    }

    /**
     * A ticket is for a unit or for a common area named by {@code location}. A member names only a
     * unit they may raise tickets for; the committee names any unit. Only a common-area ticket can
     * be shown to the whole society.
     */
    private void requirePlace(
            UUID societyId, UUID reporter, boolean committee, UUID unitId, String location, TicketVisibility visibility) {
        if (unitId == null && location == null) {
            throw HelpdeskException.invalid("Give the unit the ticket is for, or the common area as locationLabel");
        }
        if (unitId != null && visibility == TicketVisibility.COMMUNITY) {
            throw HelpdeskException.invalid("Only a common-area ticket, without a unit, can be COMMUNITY");
        }
        if (unitId == null) {
            return;
        }
        boolean allowed = committee
                ? tickets.unitExists(unitId)
                : units.allows(societyId, reporter, unitId, UnitPurpose.RAISE_TICKET,
                        units.today(societyId));
        if (!allowed) {
            throw HelpdeskException.invalid("unitId must be a unit you can raise tickets for");
        }
    }

    /** T-2026-000123: the society's own count for the year the ticket is raised in, on its calendar. */
    private String reference(UUID societyId) {
        int year = units.today(societyId).getYear();
        return "T-%d-%06d".formatted(year, tickets.nextNumber(societyId, year));
    }

    private void attach(UUID societyId, UUID ticketId, UUID commentId, UUID member, List<UUID> fileIds, Instant at) {
        if (fileIds == null || fileIds.isEmpty()) {
            return;
        }
        List<UUID> distinct = fileIds.stream().distinct().toList();
        if (tickets.attachmentCount(ticketId) + distinct.size() > MAX_ATTACHMENTS) {
            throw HelpdeskException.invalid("A ticket holds at most " + MAX_ATTACHMENTS + " attachments");
        }
        for (UUID fileId : distinct) {
            // Refused unless it is an available ticket photo this member uploaded and nothing owns yet.
            files.attach(societyId, fileId, FilePurpose.TICKET_PHOTO,
                    new StoredFiles.OwnerRecord(OWNER_TYPE, ticketId), member);
            tickets.insertAttachment(societyId, ticketId, fileId, commentId, member, at);
        }
    }

    private Ticket readable(UUID reader, Ticket ticket, boolean committeeReader) {
        if (committeeReader || ticket.report().raisedByMembershipId().equals(reader)
                || ticket.report().visibility() == TicketVisibility.COMMUNITY) {
            return ticket;
        }
        throw HelpdeskException.notFound(NOT_FOUND);
    }

    /** The caller's approved membership in the society; a caller without one is refused. */
    private UUID membership(UUID societyId, UUID userId) {
        return memberships.approvedMembershipOf(societyId, userId)
                .orElseThrow(() -> HelpdeskException.forbidden("An approved society membership is required"));
    }

    private Ticket locked(UUID ticketId) {
        return tickets.findForUpdate(ticketId).orElseThrow(() -> HelpdeskException.notFound(NOT_FOUND));
    }

    private Ticket require(UUID ticketId) {
        return tickets.find(ticketId).orElseThrow(() -> HelpdeskException.notFound(NOT_FOUND));
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private ObjectNode event(UUID ticketId, TicketStatus status) {
        return jsonMapper.createObjectNode().put("ticketId", ticketId.toString()).put("status", status.name());
    }
}
