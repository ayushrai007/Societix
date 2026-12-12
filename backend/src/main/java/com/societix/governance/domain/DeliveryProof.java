package com.societix.governance.domain;

import com.societix.platform.notification.NotificationDeliveryAttempt;
import com.societix.platform.notification.NotificationDispatch;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Proof of delivery for one notice recipient, derived from the dispatch state of the recipient's
 * notification event: SOC-31's attempt log, the event's outbox state, and the channels still left on
 * its fallback route. The full attempt history is kept alongside the summary outcome, so a failed or
 * uncertain delivery is evidence too.
 *
 * <p>The outcome is terminal ({@code FAILED}) only when nothing more can be sent: the outbox has parked
 * the event, or every channel on the route has definitively failed (its latest attempt is
 * {@code FAILED}, or {@code RETRYABLE} at SOC-31's per-channel attempt cap). While any channel on the
 * route has not been tried yet or can still be retried, and the outbox has not parked the event, the
 * outcome stays {@code PENDING}.
 *
 * @param outcome the summary: {@code DELIVERED} (a channel confirmed delivery), {@code SENT} (a
 *     provider accepted the message but has not confirmed delivery), {@code OUTCOME_UNKNOWN} (a
 *     provider result was ambiguous, so the platform stopped rather than risk a duplicate),
 *     {@code FAILED} (terminal: nothing was or will be sent) or {@code PENDING} (queued, in progress,
 *     awaiting retry, or with fallback channels still to try)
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

    /**
     * @param route the channels the event may be attempted on, in order, starting at its first channel
     * @param dispatch the event's outbox state and attempts
     */
    public static DeliveryProof from(List<String> route, NotificationDispatch dispatch) {
        List<NotificationDeliveryAttempt> history = dispatch.attempts().stream()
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
        if (dispatch.outboxState() == NotificationDispatch.OutboxState.PARKED || routeExhausted(route, history)) {
            return new DeliveryProof(DeliveryOutcome.FAILED, null, null, history);
        }
        return new DeliveryProof(DeliveryOutcome.PENDING, null, null, history);
    }

    /** Every channel on the route has an attempt and its latest attempt can never be retried. */
    private static boolean routeExhausted(List<String> route, List<NotificationDeliveryAttempt> history) {
        Map<String, NotificationDeliveryAttempt> latest = history.stream()
                .collect(Collectors.toMap(
                        NotificationDeliveryAttempt::channelKey,
                        Function.identity(),
                        BinaryOperator.maxBy(Comparator.comparingInt(NotificationDeliveryAttempt::attemptNumber))));
        return !route.isEmpty()
                && route.stream().allMatch(channel -> latest.containsKey(channel) && definitivelyFailed(latest.get(channel)));
    }

    private static boolean definitivelyFailed(NotificationDeliveryAttempt latest) {
        return "FAILED".equals(latest.status())
                || ("RETRYABLE".equals(latest.status())
                        && latest.attemptNumber() >= NotificationDeliveryAttempt.MAX_ATTEMPTS_PER_CHANNEL);
    }

    private static Optional<NotificationDeliveryAttempt> firstWithStatus(
            List<NotificationDeliveryAttempt> history, String status) {
        return history.stream().filter(attempt -> status.equals(attempt.status())).findFirst();
    }
}
