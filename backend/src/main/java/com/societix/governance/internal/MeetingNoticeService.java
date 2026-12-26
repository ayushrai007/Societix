package com.societix.governance.internal;

import com.societix.governance.data.MeetingNoticeRepository;
import com.societix.governance.data.MeetingRepository;
import com.societix.governance.data.NoticePolicyRepository;
import com.societix.governance.domain.DeliveryGroup;
import com.societix.governance.domain.DeliveryProof;
import com.societix.governance.domain.GovernanceRequestException;
import com.societix.governance.domain.Meeting;
import com.societix.governance.domain.MeetingConflictException;
import com.societix.governance.domain.MeetingNotFoundException;
import com.societix.governance.domain.MeetingNotice;
import com.societix.governance.domain.MeetingType;
import com.societix.governance.domain.NoticeContent;
import com.societix.governance.domain.NoticePeriod;
import com.societix.governance.domain.NoticePeriodViolationException;
import com.societix.governance.domain.NoticePolicy;
import com.societix.governance.domain.NoticePolicyRequiredException;
import com.societix.governance.domain.NoticeRecipient;
import com.societix.platform.identity.domain.ApprovedResidentDirectory;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.NotificationDeliveryLog;
import com.societix.platform.notification.NotificationDispatch;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.notification.ResidentChannelPreferences;
import com.societix.platform.notification.ResidentDelivery;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * SOC-160: schedules general meetings within the society's notice period, issues their notice to
 * every approved resident on the resident's preferred channel, and reports proof of delivery.
 *
 * <p>Every method runs in a transaction that, on the request path, already carries the verified
 * society as {@code app.tenant_id} (SOC-13); {@link TenantSql#setTenant(UUID)} only confirms it.
 *
 * <p>Issuing a notice is idempotent: the notice row is unique per meeting, each recipient row is
 * unique per notice and resident, and the recipient rows and their {@code notification.requested}
 * outbox events commit in one transaction. A retried or concurrent issue therefore returns the stored
 * notice and enqueues nothing, so one notice yields exactly one notification per resident. SOC-31's
 * handler keys its delivery attempts by that event, so outbox redelivery cannot resend either.
 */
@Service
public class MeetingNoticeService {

    private static final Logger logger = LoggerFactory.getLogger(MeetingNoticeService.class);
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 200;
    static final int MAX_RECEIVED_NOTICES = 100;

    private static final int HANDOVER_RECIPIENT_PAGE = 500;

    private final TenantSql tenantSql;
    private final MeetingRepository meetings;
    private final MeetingNoticeRepository notices;
    private final NoticePolicyRepository policies;
    private final ApprovedResidentDirectory residents;
    private final ResidentChannelPreferences preferences;
    private final NotificationService notifications;
    private final NotificationDeliveryLog deliveryLog;
    private final LiveQuorumService liveQuorum;

    public MeetingNoticeService(
            TenantSql tenantSql,
            MeetingRepository meetings,
            MeetingNoticeRepository notices,
            NoticePolicyRepository policies,
            ApprovedResidentDirectory residents,
            ResidentChannelPreferences preferences,
            NotificationService notifications,
            NotificationDeliveryLog deliveryLog,
            LiveQuorumService liveQuorum) {
        this.tenantSql = tenantSql;
        this.meetings = meetings;
        this.notices = notices;
        this.policies = policies;
        this.residents = residents;
        this.preferences = preferences;
        this.notifications = notifications;
        this.deliveryLog = deliveryLog;
        this.liveQuorum = liveQuorum;
    }

    /** A scheduling result; {@code created} is false when an idempotent retry returned the stored meeting. */
    public record Scheduled(Meeting meeting, boolean created) {}

    /**
     * An issuing result; {@code created} is false when the meeting's notice had already been issued.
     * {@code delivery} counts recipients by current delivery outcome, so a repeated issue shows any
     * recipient the notice never reached instead of reporting the stored notice as if all was well.
     */
    public record Issued(
            Meeting meeting,
            MeetingNotice notice,
            boolean created,
            Map<DeliveryProof.DeliveryOutcome, Integer> delivery) {}

    /** A meeting and, once issued, its notice with recipient counts by current delivery outcome. */
    public record MeetingView(
            Meeting meeting,
            Optional<MeetingNotice> notice,
            Map<DeliveryProof.DeliveryOutcome, Integer> delivery) {}

    /** A notice as its recipient reads it, with the meeting it calls (agenda, venue, date). */
    public record ReceivedNotice(Meeting meeting, MeetingNotice notice) {}

    public record RecipientProof(NoticeRecipient recipient, DeliveryProof proof) {}

    /** One page of a notice's proof of delivery, with outcome counts over every recipient. */
    public record NoticeProof(
            Meeting meeting,
            MeetingNotice notice,
            Map<DeliveryProof.DeliveryOutcome, Integer> summary,
            List<RecipientProof> recipients,
            int page,
            int size,
            int totalRecipients) {}

    /**
     * Schedules a meeting. The meeting must be at least the society's notice period (in clear days)
     * after now, so a notice issued now would be lawful under the society's rules.
     *
     * @throws NoticePolicyRequiredException if the society has not confirmed its notice period
     * @throws NoticePeriodViolationException if the meeting is inside the notice period
     * @throws MeetingConflictException if the idempotency key was used for a different meeting
     */
    @Transactional
    public Scheduled schedule(
            UUID tenantId,
            UUID actorId,
            MeetingType type,
            String title,
            String agenda,
            String venue,
            Instant scheduledAt,
            String idempotencyKey) {
        String key = idempotencyKey(idempotencyKey);
        String cleanTitle = required(title, "title");
        String cleanAgenda = required(agenda, "agenda");
        String cleanVenue = required(venue, "venue");
        Instant meetingAt = scheduledAt.truncatedTo(ChronoUnit.MICROS);
        tenantSql.setTenant(tenantId);

        Optional<Meeting> existing = meetings.findByIdempotencyKey(tenantId, key);
        if (existing.isPresent()) {
            return new Scheduled(sameMeeting(existing.get(), type, cleanTitle, cleanAgenda, cleanVenue, meetingAt), false);
        }

        int noticeDays = requirePolicy(tenantId).minimumNoticeDays();
        Instant now = now();
        requireNoticePeriod(now, meetingAt, noticeDays);
        Meeting meeting = new Meeting(
                UUID.randomUUID(),
                tenantId,
                type,
                cleanTitle,
                cleanAgenda,
                cleanVenue,
                meetingAt,
                noticeDays,
                actorId,
                key,
                now);
        if (!meetings.insert(meeting)) {
            Meeting concurrent = meetings.findByIdempotencyKey(tenantId, key)
                    .orElseThrow(() -> new MeetingConflictException("The meeting could not be scheduled"));
            return new Scheduled(sameMeeting(concurrent, type, cleanTitle, cleanAgenda, cleanVenue, meetingAt), false);
        }
        logger.atInfo()
                .addKeyValue("meetingId", meeting.id())
                .addKeyValue("meetingType", type.name())
                .addKeyValue("requiredNoticeDays", noticeDays)
                .log("Meeting scheduled");
        return new Scheduled(meeting, true);
    }

    /**
     * Issues the meeting's notice to every approved resident, each on their preferred channel. The
     * notice period is checked again against the issue time and the society's current period, taking
     * the stricter of that and the period the meeting was scheduled under.
     *
     * <p>If a resident's preferred provider has become unavailable since they chose it, delivery starts
     * on the next available channel along the SOC-31 route instead (in-app when none is left on the
     * route), so no notice is queued on a channel that cannot send. The recipient row keeps both.
     *
     * @throws MeetingNotFoundException if the meeting is not in the request's society
     * @throws NoticePolicyRequiredException if the society has not confirmed its notice period
     * @throws NoticePeriodViolationException if issuing now would give too little notice
     */
    @Transactional
    public Issued issueNotice(UUID tenantId, UUID actorId, UUID meetingId) {
        tenantSql.setTenant(tenantId);
        Meeting meeting = meeting(tenantId, meetingId);
        Optional<MeetingNotice> existing = notices.findByMeeting(tenantId, meetingId);
        if (existing.isPresent()) {
            return new Issued(meeting, existing.get(), false, deliveryTotals(tenantId, existing.get()));
        }

        int noticeDays = Math.max(meeting.requiredNoticeDays(), requirePolicy(tenantId).minimumNoticeDays());
        Instant now = now();
        requireNoticePeriod(now, meeting.scheduledAt(), noticeDays);

        NoticeContent content = NoticeContent.of(meeting, now, noticeDays);
        List<UUID> recipients = residents.approvedResidentIds(tenantId);
        Map<UUID, ResidentDelivery> channels = preferences.deliveryChannels(tenantId, recipients);
        MeetingNotice notice = new MeetingNotice(
                UUID.randomUUID(),
                meetingId,
                content.title(),
                content.body(),
                noticeDays,
                recipients.size(),
                actorId,
                now);
        if (!notices.insertNotice(tenantId, notice)) {
            MeetingNotice concurrent = notices.findByMeeting(tenantId, meetingId)
                    .orElseThrow(() -> new MeetingConflictException("The meeting notice could not be issued"));
            return new Issued(meeting, concurrent, false, deliveryTotals(tenantId, concurrent));
        }
        // SOC-161: the voter roll is frozen with the notice, on the notice's date.
        liveQuorum.freeze(tenantId, meeting, actorId, now);
        int rerouted = 0;
        for (UUID residentId : recipients) {
            ResidentDelivery delivery = channels.get(residentId);
            UUID eventId = notifications.notifyResident(new NotificationRequest(
                    tenantId,
                    residentId,
                    delivery.firstChannel(),
                    content.title(),
                    content.body(),
                    content.summary()));
            notices.insertRecipient(
                    tenantId,
                    notice.id(),
                    new NoticeRecipient(residentId, delivery.preferredChannel(), delivery.firstChannel(), eventId, now));
            if (!delivery.firstChannel().equals(delivery.preferredChannel())) {
                rerouted++;
            }
        }
        logger.atInfo()
                .addKeyValue("meetingId", meetingId)
                .addKeyValue("noticeId", notice.id())
                .addKeyValue("recipientCount", recipients.size())
                .addKeyValue("reroutedRecipientCount", rerouted)
                .log("Meeting notice issued");
        return new Issued(meeting, notice, true, deliveryTotals(tenantId, notice));
    }

    @Transactional
    public MeetingView meetingView(UUID tenantId, UUID meetingId) {
        tenantSql.setTenant(tenantId);
        Meeting meeting = meeting(tenantId, meetingId);
        Optional<MeetingNotice> notice = notices.findByMeeting(tenantId, meetingId);
        return new MeetingView(
                meeting,
                notice,
                notice.map(issued -> deliveryTotals(tenantId, issued)).orElse(null));
    }

    /**
     * Proof of delivery for the meeting's notice: per recipient, the preferred and first channels, the
     * summary outcome derived from the event's outbox state and remaining fallback route, and SOC-31's
     * full attempt history for their notification event.
     *
     * <p>Only the requested page of recipients and their attempts are read. The totals cover the whole
     * notice and are counted by the database.
     *
     * @throws MeetingNotFoundException if the meeting is absent or its notice has not been issued
     */
    // Keep whole-notice totals and paged recipient proofs on one database snapshot.
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public NoticeProof proof(UUID tenantId, UUID meetingId, int page, int size) {
        if (page < 0 || size < 1) {
            throw new GovernanceRequestException("page must be 0 or more and size must be 1 or more");
        }
        tenantSql.setTenant(tenantId);
        Meeting meeting = meeting(tenantId, meetingId);
        MeetingNotice notice = notices.findByMeeting(tenantId, meetingId)
                .orElseThrow(() -> new MeetingNotFoundException("The meeting's notice has not been issued"));
        Map<DeliveryProof.DeliveryOutcome, Integer> summary = deliveryTotals(tenantId, notice);
        int totalRecipients = summary.values().stream().mapToInt(Integer::intValue).sum();
        List<NoticeRecipient> recipients = notices.recipientPage(tenantId, notice.id(), size, (long) page * size);
        return new NoticeProof(
                meeting, notice, summary, recipientProofs(tenantId, recipients), page, size, totalRecipients);
    }

    /**
     * The notices sent to {@code residentId}, newest first (at most {@value #MAX_RECEIVED_NOTICES}). A
     * resident is a recipient whichever channel delivered the notice, so one reached on WhatsApp or SMS
     * can read the full notice, venue and agenda here although no in-app inbox item was created.
     */
    @Transactional
    public List<ReceivedNotice> noticesSentTo(UUID tenantId, UUID residentId) {
        tenantSql.setTenant(tenantId);
        return notices.meetingIdsSentTo(tenantId, residentId, MAX_RECEIVED_NOTICES).stream()
                .map(meetingId -> new ReceivedNotice(
                        meeting(tenantId, meetingId),
                        notices.findByMeeting(tenantId, meetingId).orElseThrow()))
                .toList();
    }

    /**
     * The meeting's notice as sent to {@code residentId}.
     *
     * @throws MeetingNotFoundException if the meeting is absent, its notice is not issued, or the notice
     *     was not addressed to this resident (the same answer, so it reveals nothing to others)
     */
    @Transactional
    public ReceivedNotice noticeSentTo(UUID tenantId, UUID residentId, UUID meetingId) {
        tenantSql.setTenant(tenantId);
        MeetingNotice notice = notices.findByMeeting(tenantId, meetingId)
                .filter(issued -> notices.wasSentTo(tenantId, issued.id(), residentId))
                .orElseThrow(() -> new MeetingNotFoundException("The meeting notice was not found"));
        return new ReceivedNotice(meeting(tenantId, meetingId), notice);
    }

    /** A notice as the committee handover pack records it: totals and every recipient's proof. */
    record HandoverNotice(
            Meeting meeting,
            MeetingNotice notice,
            Map<DeliveryProof.DeliveryOutcome, Integer> summary,
            List<RecipientProof> recipients,
            Map<UUID, UUID> recipientMemberships) {}

    /**
     * Every notice issued at or after {@code since}, oldest first, with its delivery totals and each
     * recipient's proof. Runs in the caller's transaction, so the pack reads notices on the same
     * snapshot as its other sections.
     */
    List<HandoverNotice> handoverNotices(UUID tenantId, Instant since) {
        return notices.meetingIdsNoticedSince(tenantId, since).stream()
                .map(meetingId -> {
                    MeetingNotice notice = notices.findByMeeting(tenantId, meetingId).orElseThrow();
                    return new HandoverNotice(
                            meeting(tenantId, meetingId),
                            notice,
                            deliveryTotals(tenantId, notice),
                            allRecipientProofs(tenantId, notice),
                            notices.recipientMemberships(tenantId, notice.id()));
                })
                .toList();
    }

    private List<RecipientProof> allRecipientProofs(UUID tenantId, MeetingNotice notice) {
        List<RecipientProof> proofs = new java.util.ArrayList<>();
        for (long offset = 0; ; offset += HANDOVER_RECIPIENT_PAGE) {
            List<NoticeRecipient> page = notices.recipientPage(tenantId, notice.id(), HANDOVER_RECIPIENT_PAGE, offset);
            proofs.addAll(recipientProofs(tenantId, page));
            if (page.size() < HANDOVER_RECIPIENT_PAGE) {
                return proofs;
            }
        }
    }

    private Meeting meeting(UUID tenantId, UUID meetingId) {
        return meetings.findById(tenantId, meetingId)
                .orElseThrow(() -> new MeetingNotFoundException("The meeting was not found"));
    }

    private List<RecipientProof> recipientProofs(UUID tenantId, List<NoticeRecipient> recipients) {
        Map<UUID, NotificationDispatch> dispatches = deliveryLog.dispatches(
                tenantId, recipients.stream().map(NoticeRecipient::notificationEventId).toList());
        // Every recipient has a foreign key to its outbox event, so its dispatch is always present.
        return recipients.stream()
                .map(recipient -> new RecipientProof(
                        recipient,
                        DeliveryProof.from(
                                NotificationChannel.routeFrom(recipient.firstChannel()),
                                dispatches.get(recipient.notificationEventId()))))
                .toList();
    }

    /** Recipients of the whole notice by current outcome, under the same rules as each recipient's proof. */
    private Map<DeliveryProof.DeliveryOutcome, Integer> deliveryTotals(UUID tenantId, MeetingNotice notice) {
        Map<DeliveryProof.DeliveryOutcome, Integer> totals = new EnumMap<>(DeliveryProof.DeliveryOutcome.class);
        for (DeliveryProof.DeliveryOutcome outcome : DeliveryProof.DeliveryOutcome.values()) {
            totals.put(outcome, 0);
        }
        for (DeliveryGroup group : notices.deliveryGroups(tenantId, notice.id())) {
            DeliveryProof.DeliveryOutcome outcome = DeliveryProof.outcomeOf(
                    NotificationChannel.routeFrom(group.firstChannel()), group.outboxState(), group.attempts());
            totals.merge(outcome, group.recipients(), Integer::sum);
        }
        return totals;
    }

    private NoticePolicy requirePolicy(UUID tenantId) {
        return policies.find(tenantId).orElseThrow(NoticePolicyRequiredException::new);
    }

    private static void requireNoticePeriod(Instant issuedAt, Instant meetingAt, int noticeDays) {
        if (!NoticePeriod.isSatisfied(issuedAt, meetingAt, noticeDays)) {
            throw new NoticePeriodViolationException(noticeDays, NoticePeriod.earliestMeetingDate(issuedAt, noticeDays));
        }
    }

    private static Meeting sameMeeting(
            Meeting stored, MeetingType type, String title, String agenda, String venue, Instant scheduledAt) {
        if (!stored.sameRequest(type, title, agenda, venue, scheduledAt)) {
            throw new MeetingConflictException("The idempotency key was already used for a different meeting");
        }
        return stored;
    }

    private static String idempotencyKey(String key) {
        if (key == null || key.isBlank() || key.strip().length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new GovernanceRequestException(
                    "Idempotency-Key must be 1 to " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return key.strip();
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new GovernanceRequestException(field + " must not be blank");
        }
        return value.strip();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
