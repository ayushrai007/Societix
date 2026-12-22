package com.societix.governance.domain;

import com.societix.platform.notification.NotificationDeliveryAttempt;
import com.societix.platform.notification.NotificationDispatch;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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
 * {@code FAILED}, or {@code RETRYABLE} at SOC-31's per-channel attempt cap). If a WhatsApp or SMS
 * attempt was left {@code STARTED} at that point, the provider may have received it, so the outcome is
 * {@code OUTCOME_UNKNOWN} instead. While any channel on the
 * route has not been tried yet or can still be retried, and the outbox has not parked the event, the
 * outcome stays {@code PENDING}.
 *
 * @param outcome the summary: {@code DELIVERED} (a channel confirmed delivery), {@code SENT} (a
 *     provider accepted the message but has not confirmed delivery), {@code OUTCOME_UNKNOWN} (a
 *     provider result was ambiguous, or a provider call was left {@code STARTED} when the event became
 *     terminal, so the platform stopped rather than risk a duplicate),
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

    /** The part of a channel attempt that decides the outcome. */
    public record AttemptState(String channelKey, int attemptNumber, String status) {}

    /**
     * @param route the channels the event may be attempted on, in order, starting at its first channel
     * @param dispatch the event's outbox state and attempts
     */
    public static DeliveryProof from(List<String> route, NotificationDispatch dispatch) {
        List<NotificationDeliveryAttempt> history = dispatch.attempts().stream()
                .sorted(Comparator.comparing(NotificationDeliveryAttempt::attemptedAt)
                        .thenComparingInt(NotificationDeliveryAttempt::attemptNumber))
                .toList();
        DeliveryOutcome outcome = outcomeOf(
                route,
                dispatch.outboxState(),
                history.stream()
                        .map(attempt -> new AttemptState(
                                attempt.channelKey(), attempt.attemptNumber(), attempt.status()))
                        .toList());
        return switch (outcome) {
            case DELIVERED -> {
                NotificationDeliveryAttempt delivered = firstWithStatus(history, "DELIVERED");
                yield new DeliveryProof(outcome, delivered.channelKey(), delivered.deliveredAt(), history);
            }
            case SENT -> {
                NotificationDeliveryAttempt sent = firstWithStatus(history, "SENT");
                yield new DeliveryProof(outcome, sent.channelKey(), sent.updatedAt(), history);
            }
            case OUTCOME_UNKNOWN, FAILED, PENDING -> new DeliveryProof(outcome, null, null, history);
        };
    }

    /**
     * The one definition of the outcome rules. A recipient's row and the totals over a whole notice both
     * use it, so they cannot disagree.
     */
    public static DeliveryOutcome outcomeOf(
            List<String> route, NotificationDispatch.OutboxState outboxState, List<AttemptState> attempts) {
        if (hasStatus(attempts, "DELIVERED")) {
            return DeliveryOutcome.DELIVERED;
        }
        if (hasStatus(attempts, "SENT")) {
            return DeliveryOutcome.SENT;
        }
        if (hasStatus(attempts, "UNKNOWN")) {
            return DeliveryOutcome.OUTCOME_UNKNOWN;
        }
        Map<String, AttemptState> latest = latestPerChannel(attempts);
        if (outboxState == NotificationDispatch.OutboxState.PARKED || routeExhausted(route, latest)) {
            return providerCallMayHaveSent(latest) ? DeliveryOutcome.OUTCOME_UNKNOWN : DeliveryOutcome.FAILED;
        }
        return DeliveryOutcome.PENDING;
    }

    private static Map<String, AttemptState> latestPerChannel(List<AttemptState> attempts) {
        return attempts.stream()
                .collect(Collectors.toMap(
                        AttemptState::channelKey,
                        Function.identity(),
                        BinaryOperator.maxBy(Comparator.comparingInt(AttemptState::attemptNumber))));
    }

    /**
     * A provider channel left in {@code STARTED} may have reached the provider before the process stopped;
     * SOC-31 treats it as an unknown outcome and never resends it. An in-app write rolls back instead.
     */
    private static boolean providerCallMayHaveSent(Map<String, AttemptState> latest) {
        return latest.values().stream()
                .anyMatch(attempt -> !"in-app".equals(attempt.channelKey()) && "STARTED".equals(attempt.status()));
    }

    /** Every channel on the route has an attempt and its latest attempt can never be retried. */
    private static boolean routeExhausted(List<String> route, Map<String, AttemptState> latest) {
        return !route.isEmpty()
                && route.stream().allMatch(channel -> latest.containsKey(channel) && definitivelyFailed(latest.get(channel)));
    }

    private static boolean definitivelyFailed(AttemptState latest) {
        return "FAILED".equals(latest.status())
                || ("RETRYABLE".equals(latest.status())
                        && latest.attemptNumber() >= NotificationDeliveryAttempt.MAX_ATTEMPTS_PER_CHANNEL);
    }

    private static boolean hasStatus(List<AttemptState> attempts, String status) {
        return attempts.stream().anyMatch(attempt -> status.equals(attempt.status()));
    }

    private static NotificationDeliveryAttempt firstWithStatus(List<NotificationDeliveryAttempt> history, String status) {
        return history.stream().filter(attempt -> status.equals(attempt.status())).findFirst().orElseThrow();
    }
}
