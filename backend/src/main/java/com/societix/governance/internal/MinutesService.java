package com.societix.governance.internal;

import com.societix.governance.data.MeetingRepository;
import com.societix.governance.data.MinutesRepository;
import com.societix.governance.domain.DocumentFolder;
import com.societix.governance.domain.DocumentKind;
import com.societix.governance.domain.DocumentVersion;
import com.societix.governance.domain.FolderVisibility;
import com.societix.governance.domain.GovernanceException;
import com.societix.governance.domain.Meeting;
import com.societix.governance.domain.Minutes;
import com.societix.governance.domain.MinutesConfirmers;
import com.societix.governance.domain.MinutesRevision;
import com.societix.governance.domain.Notice;
import com.societix.governance.domain.NoticeMarkdown;
import com.societix.governance.domain.SocietyDocument;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Minutes as versioned records (SOC-168). Each meeting has at most one minutes record; every save is a
 * new revision, so no text is ever lost. The Secretary circulates the current revision, which publishes
 * it as a MINUTES notice to every approved resident (SOC-166), and records its confirmation at a later
 * meeting, which freezes that revision, renders it as a PDF and keeps the PDF as a MINUTES document in
 * the society's {@value #FOLDER} folder (SOC-165).
 *
 * <p>A revision saved after circulation reopens the draft; circulating it again publishes a correction
 * of the earlier notice to the same frozen recipients. A copilot draft (SOC-183) lands through
 * {@link #draftFromAi} as an {@code AI_DRAFT} revision on draft minutes only, and a person must save
 * the text again before it can be circulated.
 *
 * <p>[Decided 2026-12-26] The Secretary names who may confirm minutes: a society default, and a list
 * for one minutes record, set while it is a draft, that replaces the default. A named member confirms
 * only while holding a committee role. With no one named, the Secretary confirms.
 */
@Service
public class MinutesService {

    /** The document folder that keeps confirmed minutes, created for every member when missing. */
    static final String FOLDER = "Minutes";
    static final int MAX_BODY = 20_000;
    private static final int MAX_NOTE = 500;
    /** Kinds of unrenderable text named per field in a refused confirmation. */
    private static final int MAX_UNSUPPORTED = 5;
    /** The most members one confirmers list names. */
    static final int MAX_CONFIRMERS = 20;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.ENGLISH);
    private static final DateTimeFormatter DATE_TIME =
            DateTimeFormatter.ofPattern("d MMMM uuuu 'at' h:mm a", Locale.ENGLISH);

    /** Minutes with their current revision and who may confirm them now. */
    public record View(Minutes minutes, MinutesRevision current, MinutesConfirmers.Effective confirmers) {}

    private final TenantSql tenantSql;
    private final MinutesRepository minutes;
    private final MeetingRepository meetings;
    private final NoticeService notices;
    private final DocumentService documents;
    private final StoredFiles files;
    private final BusinessCalendar calendar;
    private final AuditLog auditLog;
    private final GovernanceActor actor;

    public MinutesService(
            TenantSql tenantSql,
            MinutesRepository minutes,
            MeetingRepository meetings,
            NoticeService notices,
            DocumentService documents,
            StoredFiles files,
            BusinessCalendar calendar,
            AuditLog auditLog,
            GovernanceActor actor) {
        this.tenantSql = tenantSql;
        this.minutes = minutes;
        this.meetings = meetings;
        this.notices = notices;
        this.documents = documents;
        this.files = files;
        this.calendar = calendar;
        this.auditLog = auditLog;
        this.actor = actor;
    }

    @Transactional(readOnly = true)
    public View get(UUID tenantId, UUID meetingId) {
        tenantSql.setTenant(tenantId);
        meeting(tenantId, meetingId);
        Minutes found = minutes.forMeeting(tenantId, meetingId, false).orElseThrow(MinutesService::notFound);
        return new View(found, minutes.revision(tenantId, found.id(), found.currentRevision()).orElseThrow(),
                confirmers(tenantId, found.id()));
    }

    /** The meeting's revisions, newest first. */
    @Transactional(readOnly = true)
    public CursorPage<MinutesRevision> revisions(UUID tenantId, UUID meetingId, String cursor, int limit) {
        tenantSql.setTenant(tenantId);
        meeting(tenantId, meetingId);
        Minutes found = minutes.forMeeting(tenantId, meetingId, false).orElseThrow(MinutesService::notFound);
        String key = Cursors.decode(cursor);
        Long before = null;
        if (key != null) {
            try {
                before = Long.parseLong(key);
            } catch (NumberFormatException exception) {
                throw Cursors.invalidCursor();
            }
        }
        return CursorPage.of(minutes.revisions(tenantId, found.id(), before, limit + 1), limit,
                revision -> Long.toString(revision.number()));
    }

    @Transactional(readOnly = true)
    public MinutesRevision revision(UUID tenantId, UUID meetingId, long number) {
        tenantSql.setTenant(tenantId);
        meeting(tenantId, meetingId);
        Minutes found = minutes.forMeeting(tenantId, meetingId, false).orElseThrow(MinutesService::notFound);
        return minutes.revision(tenantId, found.id(), number)
                .orElseThrow(() -> GovernanceException.notFound("Minutes revision was not found"));
    }

    /**
     * Saves a person's text as the next revision, creating the meeting's minutes with the first one
     * ({@code expectedVersion} 0). Circulated minutes return to draft; confirmed minutes are refused.
     */
    @Transactional
    public View revise(UUID tenantId, UUID userId, UUID meetingId, long expectedVersion, String bodyMarkdown,
            String note) {
        return save(tenantId, userId, meetingId, expectedVersion, bodyMarkdown, note, MinutesRevision.Source.HUMAN);
    }

    /**
     * Lands a copilot draft (SOC-183) as the next {@code AI_DRAFT} revision of the meeting's minutes,
     * creating them when the meeting has none. It is refused once the minutes are circulated or confirmed,
     * so an AI draft only ever lands as a draft; {@code userId} is the person who asked for it.
     */
    @Transactional
    public View draftFromAi(UUID tenantId, UUID userId, UUID meetingId, String bodyMarkdown, String note) {
        return save(tenantId, userId, meetingId, null, bodyMarkdown, note, MinutesRevision.Source.AI_DRAFT);
    }

    /**
     * Publishes the current revision as a MINUTES notice to every approved resident, frozen now. A second
     * circulation, after a newer revision, goes as a correction of the earlier notice to its recipients.
     */
    @Transactional
    public View circulate(UUID tenantId, UUID userId, UUID meetingId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        UUID circulator = actor.membership(tenantId, userId);
        Meeting meeting = meeting(tenantId, meetingId);
        Minutes current = minutes.forMeeting(tenantId, meetingId, true).orElseThrow(MinutesService::notFound);
        switch (current.status()) {
            case CIRCULATED -> throw GovernanceException.conflict("The minutes are already circulated");
            case CONFIRMED -> throw GovernanceException.conflict("Confirmed minutes cannot be circulated again");
            case DRAFT -> { }
        }
        requireVersion(current, expectedVersion);
        MinutesRevision revision = minutes.revision(tenantId, current.id(), current.currentRevision()).orElseThrow();
        if (revision.source() != MinutesRevision.Source.HUMAN) {
            throw GovernanceException.conflict(
                    "The current revision is an AI draft; save it as your own revision before circulating");
        }
        String title = truncate("Minutes of the " + meeting.type().displayName() + ": " + meeting.title(), 200);
        NoticeService.View notice = current.circulation() == null
                ? publish(tenantId, userId, title, revision.bodyMarkdown())
                : notices.correct(tenantId, userId, current.circulation().noticeId(),
                        truncate("Revised minutes of the " + meeting.type().displayName() + ": " + meeting.title(), 200),
                        revision.bodyMarkdown());
        UUID noticeId = notice.notice().id();
        if (!minutes.circulate(tenantId, current.id(), current.version(), revision.number(), noticeId, circulator,
                now())) {
            throw new StaleVersionException("minutes", current.version());
        }
        auditLog.append(tenantId, AuditLog.Action.MINUTES_CIRCULATED, noticeId, "governance_minutes", current.id());
        return get(tenantId, meetingId);
    }

    /**
     * Records that a later meeting, already held, confirmed the circulated minutes. The circulated
     * revision is frozen with the SHA-256 of its text, rendered as a PDF and kept as a MINUTES document,
     * effective from the society's today, in the {@value #FOLDER} folder. Nothing about the minutes can
     * change afterwards.
     */
    @Transactional
    public View confirm(UUID tenantId, UUID userId, UUID meetingId, long expectedVersion, UUID confirmingMeetingId) {
        tenantSql.setTenant(tenantId);
        UUID confirmer = actor.membership(tenantId, userId);
        Meeting meeting = meeting(tenantId, meetingId);
        // The row first, so the record's own list cannot change; then the society's confirmers lock, held
        // until commit, so a change of the default waits for this confirmation, or this confirmation reads
        // the change. V64's lock order: the same as a confirmation written straight to the table, whose
        // trigger takes the lock once the UPDATE holds the row.
        Minutes current = minutes.forMeeting(tenantId, meetingId, true).orElseThrow(MinutesService::notFound);
        minutes.lockSocietyConfirmers(tenantId, true);
        requireConfirmer(tenantId, current, confirmer);
        switch (current.status()) {
            case DRAFT -> throw GovernanceException.conflict("Only circulated minutes can be confirmed");
            case CONFIRMED -> throw GovernanceException.conflict("The minutes are already confirmed");
            case CIRCULATED -> { }
        }
        requireVersion(current, expectedVersion);
        if (confirmingMeetingId == null) {
            throw GovernanceException.invalid("confirmingMeetingId is required");
        }
        Meeting confirming = meetings.findById(tenantId, confirmingMeetingId)
                .orElseThrow(() -> GovernanceException.invalid("confirmingMeetingId is not a meeting of this society"));
        if (!confirming.scheduledAt().isAfter(meeting.scheduledAt())) {
            throw GovernanceException.invalid("Minutes are confirmed at a later meeting than the one they record");
        }
        Instant confirmedAt = now();
        if (confirming.scheduledAt().isAfter(confirmedAt)) {
            throw GovernanceException.conflict("The confirming meeting has not been held yet");
        }
        MinutesRevision revision = minutes.revision(tenantId, current.id(), current.currentRevision()).orElseThrow();
        requireRenderable(revision, meeting, confirming);
        String textSha256 = sha256(revision.bodyMarkdown());
        ZoneId zone = calendar.zone(tenantId);
        String heading = "Minutes of the " + meeting.type().displayName() + ": " + meeting.title();
        String confirmedAtMeeting = confirming.type().displayName() + ": " + confirming.title() + ", held on "
                + DATE.format(confirming.scheduledAt().atZone(zone));
        byte[] pdf = MinutesPdf.render(new MinutesPdf.Content(
                heading,
                List.of(
                        "Held on " + DATE_TIME.format(meeting.scheduledAt().atZone(zone)) + ", " + meeting.venue(),
                        "Confirmed at the " + confirmedAtMeeting,
                        "Revision " + revision.number() + ", recorded as confirmed on "
                                + DATE.format(confirmedAt.atZone(zone))),
                NoticeMarkdown.toPlainText(revision.bodyMarkdown()),
                "Text SHA-256 " + textSha256,
                confirmedAt));
        StoredFiles.Stored stored = files.store(tenantId, FilePurpose.DOCUMENT, FilePurpose.ContentTypes.PDF, pdf, confirmer);
        DocumentFolder folder = documents.folderNamed(tenantId, confirmer, FOLDER, FolderVisibility.ALL_MEMBERS);
        SocietyDocument document = documents.create(tenantId, userId, folder.id(), DocumentKind.MINUTES,
                truncate(heading, 200), stored.fileId(), calendar.today(tenantId),
                truncate("Confirmed at the " + confirmedAtMeeting, MAX_NOTE));
        DocumentVersion version = document.version(1).orElseThrow();
        Minutes.Confirmation confirmation = new Minutes.Confirmation(revision.number(), confirming.id(), confirmer,
                confirmedAt, textSha256, document.id(), version.id(), stored.fileId(), stored.sha256());
        if (!minutes.confirm(tenantId, current.id(), current.version(), confirmation)) {
            throw new StaleVersionException("minutes", current.version());
        }
        auditLog.append(tenantId, AuditLog.Action.MINUTES_CONFIRMED, current.id(), "governance_minutes", current.id());
        return get(tenantId, meetingId);
    }

    /** The society's default confirmers; version 0 with no one named when the Secretary has named none. */
    @Transactional(readOnly = true)
    public MinutesConfirmers societyConfirmers(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        return minutes.confirmers(tenantId, null);
    }

    /**
     * Makes {@code membershipIds} the society's default confirmers, for every minutes record without a
     * list of its own, until it is confirmed. An empty list names no one, so the Secretary confirms. The
     * same members again change nothing, so a repeated request answers the list it made.
     */
    @Transactional
    public MinutesConfirmers nameSocietyConfirmers(UUID tenantId, UUID userId, long expectedVersion,
            List<UUID> membershipIds) {
        tenantSql.setTenant(tenantId);
        UUID namer = actor.membership(tenantId, userId);
        List<UUID> named = confirmersToName(tenantId, membershipIds);
        minutes.lockSocietyConfirmers(tenantId, false);
        MinutesConfirmers current = minutes.confirmers(tenantId, null);
        if (Set.copyOf(current.membershipIds()).equals(Set.copyOf(named))) {
            return current;
        }
        if (current.version() != expectedVersion) {
            throw new StaleVersionException("minutes confirmers", current.version());
        }
        UUID id = UUID.randomUUID();
        minutes.insertConfirmers(tenantId, id, null, current.version() + 1, named, namer);
        auditLog.append(tenantId, AuditLog.Action.MINUTES_CONFIRMERS_NAMED, id, "governance_minutes_confirmers", id);
        return minutes.confirmers(tenantId, null);
    }

    /**
     * Makes {@code membershipIds} the members who may confirm this meeting's minutes, in place of the
     * society's default. Only draft minutes take a list: circulated minutes are first reopened by a new
     * revision, and confirmed minutes never change. An empty list returns the minutes to the default.
     * {@code expectedVersion} is the version of the minutes' own list, 0 when they have none.
     */
    @Transactional
    public View nameConfirmers(UUID tenantId, UUID userId, UUID meetingId, long expectedVersion,
            List<UUID> membershipIds) {
        tenantSql.setTenant(tenantId);
        UUID namer = actor.membership(tenantId, userId);
        meeting(tenantId, meetingId);
        Minutes current = minutes.forMeeting(tenantId, meetingId, true).orElseThrow(MinutesService::notFound);
        switch (current.status()) {
            case CONFIRMED -> throw GovernanceException.conflict("Confirmed minutes cannot change");
            case CIRCULATED -> throw GovernanceException.conflict("Confirmers are named before the minutes are "
                    + "circulated; save a new revision to reopen the draft first");
            case DRAFT -> { }
        }
        List<UUID> named = confirmersToName(tenantId, membershipIds);
        MinutesConfirmers own = minutes.confirmers(tenantId, current.id());
        if (Set.copyOf(own.membershipIds()).equals(Set.copyOf(named))) {
            return get(tenantId, meetingId);
        }
        if (own.version() != expectedVersion) {
            throw new StaleVersionException("minutes confirmers", own.version());
        }
        UUID id = UUID.randomUUID();
        minutes.insertConfirmers(tenantId, id, current.id(), own.version() + 1, named, namer);
        auditLog.append(tenantId, AuditLog.Action.MINUTES_CONFIRMERS_NAMED, id, "governance_minutes", current.id());
        return get(tenantId, meetingId);
    }

    private MinutesConfirmers.Effective confirmers(UUID tenantId, UUID minutesId) {
        return MinutesConfirmers.Effective.of(minutes.confirmers(tenantId, minutesId), minutes.confirmers(tenantId, null));
    }

    /**
     * Refuses a confirmation by anyone the minutes do not allow: a member not named, or named but no longer
     * holding a committee role; with no one named, anyone not holding the SECRETARY role.
     */
    private void requireConfirmer(UUID tenantId, Minutes current, UUID confirmer) {
        MinutesConfirmers.Effective allowed = confirmers(tenantId, current.id());
        Set<Role> roles = actor.committee(tenantId).getOrDefault(confirmer, Set.of());
        if (allowed.source() == MinutesConfirmers.Source.SECRETARY) {
            if (!roles.contains(Role.SECRETARY)) {
                throw GovernanceException.forbidden("No one is named to confirm these minutes, so only the "
                        + "Secretary can confirm them");
            }
            return;
        }
        if (!allowed.membershipIds().contains(confirmer)) {
            throw GovernanceException.forbidden("You are not named to confirm these minutes");
        }
        if (roles.isEmpty()) {
            throw GovernanceException.forbidden(
                    "You are named to confirm these minutes but no longer hold a committee role");
        }
    }

    /** The members to name: distinct, at most {@value #MAX_CONFIRMERS}, each an approved committee member now. */
    private List<UUID> confirmersToName(UUID tenantId, List<UUID> membershipIds) {
        if (membershipIds == null) {
            throw GovernanceException.invalid("membershipIds is required; an empty list names no one");
        }
        if (membershipIds.size() > MAX_CONFIRMERS) {
            throw GovernanceException.invalid("At most " + MAX_CONFIRMERS + " members can be named to confirm minutes");
        }
        // Not contains(null): an immutable list throws on it.
        if (membershipIds.stream().anyMatch(Objects::isNull)
                || new HashSet<>(membershipIds).size() != membershipIds.size()) {
            throw GovernanceException.invalid("membershipIds must name each member once");
        }
        Set<UUID> committee = actor.committee(tenantId).keySet();
        if (!committee.containsAll(membershipIds)) {
            throw GovernanceException.invalid(
                    "Only approved members who hold a committee role in this society can be named to confirm minutes");
        }
        return List.copyOf(membershipIds);
    }

    private View save(UUID tenantId, UUID userId, UUID meetingId, Long expectedVersion, String bodyMarkdown,
            String note, MinutesRevision.Source source) {
        tenantSql.setTenant(tenantId);
        UUID author = actor.membership(tenantId, userId);
        Meeting meeting = meeting(tenantId, meetingId);
        if (meeting.scheduledAt().isAfter(Instant.now())) {
            throw GovernanceException.conflict("Minutes can be written once the meeting has started");
        }
        String body = body(bodyMarkdown);
        String cleanNote = note(note);
        Optional<Minutes> existing = minutes.forMeeting(tenantId, meetingId, true);
        if (existing.isEmpty()) {
            if (expectedVersion != null && expectedVersion != 0) {
                throw new StaleVersionException("minutes", 0);
            }
            minutes.insert(tenantId, UUID.randomUUID(), meetingId, author);
            existing = minutes.forMeeting(tenantId, meetingId, true);
        }
        Minutes current = existing.orElseThrow();
        if (current.status() == Minutes.Status.CONFIRMED) {
            throw GovernanceException.conflict("Confirmed minutes cannot change");
        }
        if (source == MinutesRevision.Source.AI_DRAFT && current.status() != Minutes.Status.DRAFT) {
            throw GovernanceException.conflict("An AI draft can only be added to draft minutes");
        }
        if (expectedVersion != null) {
            requireVersion(current, expectedVersion);
        }
        minutes.insertRevision(tenantId, UUID.randomUUID(), current.id(), current.currentRevision() + 1, body, source,
                cleanNote, author);
        return get(tenantId, meetingId);
    }

    private NoticeService.View publish(UUID tenantId, UUID userId, String title, String body) {
        NoticeService.View draft = notices.draft(tenantId, userId, Notice.Kind.MINUTES, Notice.Audience.ALL_RESIDENTS,
                title, body, null);
        return notices.publish(tenantId, userId, draft.notice().id(), draft.notice().version());
    }

    private Meeting meeting(UUID tenantId, UUID meetingId) {
        return meetings.findById(tenantId, meetingId)
                .orElseThrow(() -> GovernanceException.notFound("Meeting was not found"));
    }

    private static void requireVersion(Minutes current, long expectedVersion) {
        if (current.version() != expectedVersion) {
            throw new StaleVersionException("minutes", current.version());
        }
    }

    private static String body(String body) {
        String value = body == null ? "" : body.strip();
        if (value.isEmpty() || value.length() > MAX_BODY) {
            throw GovernanceException.invalid("bodyMarkdown must have 1 to " + MAX_BODY + " characters");
        }
        return value;
    }

    private static String note(String note) {
        if (note == null || note.isBlank()) {
            return null;
        }
        String value = note.strip();
        if (value.length() > MAX_NOTE) {
            throw GovernanceException.invalid("note must have at most " + MAX_NOTE + " characters");
        }
        return value;
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max - 1) + "…";
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * Refuses confirmation, before anything is frozen or stored, when the PDF cannot show the revision's
     * text or the meetings' titles and venue exactly, naming each kind of text and where it first occurs.
     */
    private static void requireRenderable(MinutesRevision revision, Meeting meeting, Meeting confirming) {
        Map<String, String> texts = new LinkedHashMap<>();
        texts.put("revision " + revision.number(), revision.bodyMarkdown());
        texts.put("the meeting title", meeting.title());
        texts.put("the meeting venue", meeting.venue());
        texts.put("the confirming meeting's title", confirming.title());
        List<String> problems = new ArrayList<>();
        texts.forEach((where, text) -> {
            List<MinutesPdf.Unsupported> unsupported = MinutesPdf.unsupported(text == null ? "" : text);
            if (!unsupported.isEmpty()) {
                List<String> described = unsupported.stream().limit(MAX_UNSUPPORTED)
                        .map(MinutesPdf.Unsupported::describe).toList();
                problems.add("in " + where + ": " + String.join("; ", described)
                        + (unsupported.size() > MAX_UNSUPPORTED
                                ? "; and " + (unsupported.size() - MAX_UNSUPPORTED) + " more kinds" : ""));
            }
        });
        if (!problems.isEmpty()) {
            throw GovernanceException.invalid("The minutes PDF cannot show this text exactly, so the minutes were "
                    + "not confirmed. " + capitalise(String.join(". In ", problems)) + ". The PDF shows Latin, "
                    + "Greek and Cyrillic text with common punctuation and symbols such as the rupee sign; "
                    + "other scripts, Indian scripts among them, are not supported in the PDF yet. Save and circulate a revision without "
                    + "that text, or correct the meeting, then confirm again.");
        }
    }

    private static String capitalise(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private static GovernanceException notFound() {
        return GovernanceException.notFound("The meeting has no minutes yet");
    }
}
