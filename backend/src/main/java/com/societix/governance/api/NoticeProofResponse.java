package com.societix.governance.api;

import com.societix.governance.domain.DeliveryProof;
import com.societix.governance.internal.MeetingNoticeService;
import com.societix.platform.notification.NotificationDeliveryAttempt;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Proof-of-delivery report for a meeting notice: outcome counts over all recipients, and one page of
 * recipients with each one's preferred channel, summary outcome and full channel-attempt history.
 */
public record NoticeProofResponse(
        UUID meetingId,
        UUID noticeId,
        Instant meetingScheduledAt,
        Instant issuedAt,
        int requiredNoticeDays,
        int totalRecipients,
        Map<DeliveryProof.DeliveryOutcome, Integer> summary,
        int page,
        int size,
        int totalPages,
        List<Recipient> recipients) {

    public record Recipient(
            UUID residentId,
            String preferredChannel,
            String firstChannel,
            UUID notificationEventId,
            Instant queuedAt,
            DeliveryProof.DeliveryOutcome outcome,
            String outcomeChannel,
            Instant outcomeAt,
            List<Attempt> attempts) {}

    public record Attempt(
            String channel,
            int attemptNumber,
            String status,
            Instant attemptedAt,
            Instant deliveredAt,
            Instant updatedAt) {

        static Attempt from(NotificationDeliveryAttempt attempt) {
            return new Attempt(
                    attempt.channelKey(),
                    attempt.attemptNumber(),
                    attempt.status(),
                    attempt.attemptedAt(),
                    attempt.deliveredAt(),
                    attempt.updatedAt());
        }
    }

    static NoticeProofResponse from(MeetingNoticeService.NoticeProof proof) {
        int totalPages = (proof.totalRecipients() + proof.size() - 1) / proof.size();
        return new NoticeProofResponse(
                proof.meeting().id(),
                proof.notice().id(),
                proof.meeting().scheduledAt(),
                proof.notice().issuedAt(),
                proof.notice().requiredNoticeDays(),
                proof.totalRecipients(),
                proof.summary(),
                proof.page(),
                proof.size(),
                totalPages,
                proof.recipients().stream()
                        .map(recipient -> new Recipient(
                                recipient.recipient().residentId(),
                                recipient.recipient().preferredChannel(),
                                recipient.recipient().firstChannel(),
                                recipient.recipient().notificationEventId(),
                                recipient.recipient().queuedAt(),
                                recipient.proof().outcome(),
                                recipient.proof().channel(),
                                recipient.proof().at(),
                                recipient.proof().attempts().stream().map(Attempt::from).toList()))
                        .toList());
    }
}
