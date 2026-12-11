package com.societix.governance.domain;

import com.societix.platform.notification.NotificationDeliveryAttempt;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Proof of delivery for one notice recipient, derived from SOC-31's attempt log for the recipient's
 * notification event. The full attempt history is kept alongside the summary outcome, so a failed or
 * uncertain delivery is evidence too.
 *
 * @param outcome the summary: {@code DELIVERED} (a channel confirmed delivery), {@code SENT} (a
 *     provider accepted the message but has not confirmed delivery), {@code OUTCOME_UNKNOWN} (a
 *     provider result was ambiguous), {@code FAILED} (every attempt failed definitively) or
 *     {@code PENDING} (queued, in progress or awaiting retry)
 * @param channel the channel that delivered or sent it, when there is one
 * @param at when it was delivered (or accepted for {@code SENT}), when there is one
 */
public record DeliveryProof(
        DeliveryOutcome outcome, String channel, Instant at, List<NotificationDeliveryAttempt> attempts) {

    public enum DeliveryOutcome {
        DELIVERED,
        SENT,
        OUTCOME_UNKNOWN,
        FAILED,
        PENDING
    }

    public static DeliveryProof from(List<NotificationDeliveryAttempt> attempts) {
        List<NotificationDeliveryAttempt> history = attempts.stream()
                .sorted(Comparator.comparing(NotificationDeliveryAttempt::attemptedAt)
                        .thenComparingInt(NotificationDeliveryAttempt::attemptNumber))
                .toList();
        Optional<NotificationDeliveryAttempt> delivered = firstWithStatus(history, "DELIVERED");
        if (delivered.isPresent()) {
            return new DeliveryProof(
                    DeliveryOutcome.DELIVERED, delivered.get().channelKey(), delivered.get().deliveredAt(), history);
        }
        Optional<NotificationDeliveryAttempt> sent = firstWithStatus(history, "SENT");
        if (sent.isPresent()) {
            return new DeliveryProof(DeliveryOutcome.SENT, sent.get().channelKey(), sent.get().updatedAt(), history);
        }
        if (firstWithStatus(history, "UNKNOWN").isPresent()) {
            return new DeliveryProof(DeliveryOutcome.OUTCOME_UNKNOWN, null, null, history);
        }
        if (!history.isEmpty() && history.stream().allMatch(attempt -> "FAILED".equals(attempt.status()))) {
            return new DeliveryProof(DeliveryOutcome.FAILED, null, null, history);
        }
        return new DeliveryProof(DeliveryOutcome.PENDING, null, null, history);
    }

    private static Optional<NotificationDeliveryAttempt> firstWithStatus(
            List<NotificationDeliveryAttempt> history, String status) {
        return history.stream().filter(attempt -> status.equals(attempt.status())).findFirst();
    }
}
