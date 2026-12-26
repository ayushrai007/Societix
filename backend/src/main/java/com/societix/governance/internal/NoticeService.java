package com.societix.governance.internal;

import com.societix.governance.data.NoticeRepository;
import com.societix.governance.domain.GovernanceException;
import com.societix.governance.domain.Notice;
import com.societix.governance.domain.NoticeMarkdown;
import com.societix.platform.identity.domain.ApprovedResidentDirectory;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.notification.ResidentChannelPreferences;
import com.societix.platform.notification.ResidentDelivery;
import com.societix.platform.web.StaleVersionException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * General notices and circulars (SOC-166). A committee member drafts a notice; the Secretary publishes
 * it. Publishing freezes the audience: the delivery rows and their {@code notification.requested}
 * outbox events are written in the same transaction, each on the resident's preferred channel (or the
 * next available one). A published notice never changes. A correction is a new published notice that
 * points at the original and goes to the original's recipients.
 */
@Service
public class NoticeService {

    static final ZoneId SOCIETY_ZONE = ZoneId.of("Asia/Kolkata");
    static final int MAX_RECEIVED = 100;
    private static final int SUMMARY_LENGTH = 280;

    /** A notice ready for any reader, with its body rendered from the allow-listed Markdown. */
    public record View(Notice notice, String bodyHtml, List<UUID> correctionIds) {}

    /** A notice as a recipient sees it. */
    public record ReceivedView(Notice notice, String bodyHtml, Instant readAt, boolean expired) {}

    private final TenantSql tenantSql;
    private final NoticeRepository notices;
    private final ApprovedResidentDirectory residents;
    private final ResidentChannelPreferences preferences;
    private final NotificationService notifications;
    private final GovernanceActor actor;

    public NoticeService(
            TenantSql tenantSql,
            NoticeRepository notices,
            ApprovedResidentDirectory residents,
            ResidentChannelPreferences preferences,
            NotificationService notifications,
            GovernanceActor actor) {
        this.tenantSql = tenantSql;
        this.notices = notices;
        this.residents = residents;
        this.preferences = preferences;
        this.notifications = notifications;
        this.actor = actor;
    }

    @Transactional
    public View draft(UUID societyId, UUID userId, Notice.Kind kind, Notice.Audience audience, String title,
            String bodyMarkdown, LocalDate expiresOn) {
        tenantSql.setTenant(societyId);
        UUID author = actor.membership(societyId, userId);
        Instant now = now();
        Notice notice = new Notice(UUID.randomUUID(), required(kind, "kind"), required(audience, "audience"),
                title(title), body(bodyMarkdown), expiry(expiresOn), Notice.Status.DRAFT, 0, null, author, now, now,
                null, null, null);
        notices.insert(societyId, notice);
        return view(notice);
    }

    /** Changes a draft at {@code expectedVersion}; a field left null keeps its value. */
    @Transactional
    public View edit(UUID societyId, UUID userId, UUID noticeId, long expectedVersion, Notice.Kind kind,
            Notice.Audience audience, String title, String bodyMarkdown, LocalDate expiresOn) {
        tenantSql.setTenant(societyId);
        actor.membership(societyId, userId);
        Notice current = notices.lock(noticeId).orElseThrow(NoticeService::notFound);
        if (current.status() == Notice.Status.PUBLISHED) {
            throw GovernanceException.conflict("A published notice cannot change; publish a correction");
        }
        Notice changed = new Notice(current.id(), kind == null ? current.kind() : kind,
                audience == null ? current.audience() : audience,
                title == null ? current.title() : title(title),
                bodyMarkdown == null ? current.bodyMarkdown() : body(bodyMarkdown),
                expiresOn == null ? current.expiresOn() : expiry(expiresOn), current.status(), current.version(),
                null, current.createdByMembershipId(), current.createdAt(), current.updatedAt(), null, null, null);
        if (!notices.updateDraft(changed, expectedVersion)) {
            throw new StaleVersionException("notice", current.version());
        }
        return get(societyId, noticeId);
    }

    /**
     * Publishes a draft at {@code expectedVersion} to its audience as it stands now. An audience with
     * no approved member, or an expiry date already past, is refused.
     */
    @Transactional
    public View publish(UUID societyId, UUID userId, UUID noticeId, long expectedVersion) {
        tenantSql.setTenant(societyId);
        UUID publisher = actor.membership(societyId, userId);
        Notice draft = notices.lock(noticeId).orElseThrow(NoticeService::notFound);
        if (draft.status() == Notice.Status.PUBLISHED) {
            throw GovernanceException.conflict("The notice is already published");
        }
        if (draft.version() != expectedVersion) {
            throw new StaleVersionException("notice", draft.version());
        }
        if (draft.expiredOn(today())) {
            throw GovernanceException.invalid("The notice's expiry date has passed");
        }
        List<UUID> recipients = audience(societyId, draft.audience());
        if (recipients.isEmpty()) {
            throw GovernanceException.conflict("No approved member is in the notice's audience");
        }
        Instant now = now();
        if (!notices.publish(noticeId, expectedVersion, publisher, now, recipients.size())) {
            throw new StaleVersionException("notice", draft.version());
        }
        deliver(societyId, noticeId, draft, recipients, now);
        return get(societyId, noticeId);
    }

    /**
     * Publishes a correction of a published notice to the same recipients, frozen at the original's
     * publication. The original stays as it was; readers find the correction through it.
     */
    @Transactional
    public View correct(UUID societyId, UUID userId, UUID noticeId, String title, String bodyMarkdown) {
        tenantSql.setTenant(societyId);
        UUID publisher = actor.membership(societyId, userId);
        Notice original = notices.lock(noticeId).orElseThrow(NoticeService::notFound);
        if (original.status() != Notice.Status.PUBLISHED) {
            throw GovernanceException.conflict("Only a published notice can be corrected; edit the draft instead");
        }
        List<UUID> recipients = notices.recipientIds(noticeId);
        String correctionTitle = title == null || title.isBlank()
                ? title(truncate("Correction: " + original.title(), 200))
                : title(title);
        Instant now = now();
        Notice correction = new Notice(UUID.randomUUID(), original.kind(), original.audience(), correctionTitle,
                body(bodyMarkdown), original.expiresOn(), Notice.Status.PUBLISHED, 1, noticeId, publisher, now, now,
                publisher, now, recipients.size());
        notices.insert(societyId, correction);
        deliver(societyId, correction.id(), correction, recipients, now);
        return get(societyId, correction.id());
    }

    @Transactional(readOnly = true)
    public View get(UUID societyId, UUID noticeId) {
        tenantSql.setTenant(societyId);
        return view(notices.find(noticeId).orElseThrow(NoticeService::notFound));
    }

    @Transactional(readOnly = true)
    public List<View> page(UUID societyId, Notice.Status status, int page, int size) {
        tenantSql.setTenant(societyId);
        return notices.page(status, page, size).stream().map(this::view).toList();
    }

    /** One page of a published notice's recipients; {@code read} filters on whether they have read it. */
    @Transactional(readOnly = true)
    public List<NoticeRepository.Delivery> recipients(UUID societyId, UUID noticeId, Boolean read, int page, int size) {
        tenantSql.setTenant(societyId);
        notices.find(noticeId).orElseThrow(NoticeService::notFound);
        return notices.deliveries(noticeId, read, page, size);
    }

    /** The published notices sent to the resident, newest first, at most {@value #MAX_RECEIVED}. */
    @Transactional(readOnly = true)
    public List<ReceivedView> sentTo(UUID societyId, UUID residentId) {
        tenantSql.setTenant(societyId);
        LocalDate today = today();
        return notices.sentTo(residentId, MAX_RECEIVED).stream()
                .map(received -> received(received, today))
                .toList();
    }

    /** One notice sent to the resident; a notice they were not sent is not found. */
    @Transactional(readOnly = true)
    public ReceivedView sentTo(UUID societyId, UUID residentId, UUID noticeId) {
        tenantSql.setTenant(societyId);
        return notices.sentTo(residentId, noticeId)
                .map(received -> received(received, today()))
                .orElseThrow(NoticeService::notFound);
    }

    /** Records that the resident read the notice; reading it again keeps the first time. */
    @Transactional
    public ReceivedView markRead(UUID societyId, UUID residentId, UUID noticeId) {
        tenantSql.setTenant(societyId);
        notices.markRead(residentId, noticeId);
        return sentTo(societyId, residentId, noticeId);
    }

    private void deliver(UUID societyId, UUID noticeId, Notice notice, List<UUID> recipients, Instant now) {
        Map<UUID, ResidentDelivery> channels = preferences.deliveryChannels(societyId, recipients);
        String title = notice.kind() == Notice.Kind.EMERGENCY ? truncate("Emergency: " + notice.title(), 200)
                : notice.title();
        String body = NoticeMarkdown.toPlainText(notice.bodyMarkdown());
        String summary = truncate(body.replaceAll("\\s+", " "), SUMMARY_LENGTH);
        for (UUID residentId : recipients) {
            ResidentDelivery delivery = channels.get(residentId);
            UUID eventId = notifications.notifyResident(new NotificationRequest(
                    societyId, residentId, delivery.firstChannel(), title, body, summary));
            notices.insertDelivery(societyId, noticeId, new NoticeRepository.Delivery(
                    residentId, delivery.preferredChannel(), delivery.firstChannel(), eventId, now, null));
        }
    }

    private List<UUID> audience(UUID societyId, Notice.Audience audience) {
        return switch (audience) {
            case ALL_RESIDENTS -> residents.approvedResidentIds(societyId);
            case OWNERS -> residents.approvedResidentIdsWithAnyRole(societyId, Set.of(Role.OWNER));
            case COMMITTEE -> residents.approvedResidentIdsWithAnyRole(societyId, Role.COMMITTEE_ROLES);
        };
    }

    private View view(Notice notice) {
        return new View(notice, NoticeMarkdown.toHtml(notice.bodyMarkdown()),
                notices.corrections(notice.id()).stream().map(Notice::id).toList());
    }

    private static ReceivedView received(NoticeRepository.Received received, LocalDate today) {
        Notice notice = received.notice();
        return new ReceivedView(notice, NoticeMarkdown.toHtml(notice.bodyMarkdown()), received.readAt(),
                notice.expiredOn(today));
    }

    private LocalDate expiry(LocalDate expiresOn) {
        if (expiresOn != null && expiresOn.isBefore(today())) {
            throw GovernanceException.invalid("expiresOn cannot be in the past");
        }
        return expiresOn;
    }

    private static <T> T required(T value, String field) {
        if (value == null) {
            throw GovernanceException.invalid(field + " is required");
        }
        return value;
    }

    private static String title(String title) {
        String value = title == null ? "" : title.strip();
        if (value.isEmpty() || value.length() > 200) {
            throw GovernanceException.invalid("title must have 1 to 200 characters");
        }
        return value;
    }

    private static String body(String body) {
        String value = body == null ? "" : body.strip();
        if (value.isEmpty() || value.length() > 20_000) {
            throw GovernanceException.invalid("bodyMarkdown must have 1 to 20000 characters");
        }
        return value;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max - 1) + "…";
    }

    private static GovernanceException notFound() {
        return GovernanceException.notFound("Notice was not found");
    }

    static LocalDate today() {
        return LocalDate.now(SOCIETY_ZONE);
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
