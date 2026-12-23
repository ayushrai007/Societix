package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.governance.domain.DeliveryProof.DeliveryOutcome;
import com.societix.platform.notification.NotificationDeliveryAttempt;
import com.societix.platform.notification.NotificationDispatch;
import com.societix.platform.notification.NotificationDispatch.OutboxState;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * SOC-160 AC2 unit coverage: the proof outcome derived from SOC-31's attempt log, the event's outbox
 * state, and the channels left on its fallback route.
 */
class DeliveryProofTest {

    private static final UUID EVENT = UUID.randomUUID();
    private static final Instant T0 = Instant.parse("2026-12-01T04:30:00Z");
    private static final List<String> FROM_IN_APP = List.of("in-app", "whatsapp", "sms");
    private static final List<String> FROM_WHATSAPP = List.of("whatsapp", "sms");

    @Test
    void queuedEventWithNoAttemptYetIsPending() {
        DeliveryProof proof = proof(FROM_IN_APP, OutboxState.QUEUED);

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.PENDING);
        assertThat(proof.channel()).isNull();
        assertThat(proof.attempts()).isEmpty();
    }

    @Test
    void eventParkedBeforeAnyAttemptIsTerminalFailure() {
        DeliveryProof proof = proof(FROM_IN_APP, OutboxState.PARKED);

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.FAILED);
        assertThat(proof.attempts()).isEmpty();
    }

    @Test
    void eventParkedAfterRetryableAttemptsIsTerminalFailure() {
        assertThat(proof(FROM_WHATSAPP, OutboxState.PARKED, attempt("whatsapp", 1, "RETRYABLE", 0, null)).outcome())
                .isEqualTo(DeliveryOutcome.FAILED);
    }

    @Test
    void firstChannelFailingWhileLaterFallbackHasNotStartedIsPending() {
        DeliveryProof proof = proof(FROM_WHATSAPP, OutboxState.QUEUED, attempt("whatsapp", 1, "FAILED", 0, null));

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.PENDING);
        assertThat(proof.attempts()).hasSize(1);
    }

    @Test
    void firstChannelExhaustedWhileFallbackIsRetryingIsPending() {
        assertThat(proof(
                                FROM_WHATSAPP,
                                OutboxState.QUEUED,
                                attempt("whatsapp", 3, "RETRYABLE", 0, null),
                                attempt("sms", 1, "RETRYABLE", 5, null))
                        .outcome())
                .isEqualTo(DeliveryOutcome.PENDING);
    }

    @Test
    void everyChannelOnTheRouteFailedIsTerminalFailure() {
        DeliveryProof proof = proof(
                FROM_WHATSAPP,
                OutboxState.PROCESSED,
                attempt("whatsapp", 1, "FAILED", 0, null),
                attempt("sms", 1, "FAILED", 1, null));

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.FAILED);
        assertThat(proof.channel()).isNull();
        assertThat(proof.attempts()).extracting(NotificationDeliveryAttempt::channelKey)
                .containsExactly("whatsapp", "sms");
    }

    @Test
    void lastChannelRetryableAtTheAttemptCapIsTerminalFailure() {
        assertThat(proof(
                                FROM_WHATSAPP,
                                OutboxState.QUEUED,
                                attempt("whatsapp", 1, "FAILED", 0, null),
                                attempt("sms", NotificationDeliveryAttempt.MAX_ATTEMPTS_PER_CHANNEL, "RETRYABLE", 5, null))
                        .outcome())
                .isEqualTo(DeliveryOutcome.FAILED);
    }

    @Test
    void retryableBelowTheCapIsPending() {
        assertThat(proof(List.of("sms"), OutboxState.QUEUED, attempt("sms", 2, "RETRYABLE", 0, null)).outcome())
                .isEqualTo(DeliveryOutcome.PENDING);
    }

    @Test
    void confirmedDeliveryRecordsChannelAndDeliveryTime() {
        Instant deliveredAt = T0.plusSeconds(5);
        DeliveryProof proof =
                proof(FROM_IN_APP, OutboxState.PROCESSED, attempt("in-app", 1, "DELIVERED", 0, deliveredAt));

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.DELIVERED);
        assertThat(proof.channel()).isEqualTo("in-app");
        assertThat(proof.at()).isEqualTo(deliveredAt);
    }

    @Test
    void fallbackDeliveryAfterAFailedChannelIsDeliveredOnTheFallback() {
        DeliveryProof proof = proof(
                FROM_WHATSAPP,
                OutboxState.PROCESSED,
                attempt("whatsapp", 1, "FAILED", 0, null),
                attempt("sms", 1, "SENT", 1, null));

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.SENT);
        assertThat(proof.channel()).isEqualTo("sms");
        assertThat(proof.at()).isEqualTo(T0.plusSeconds(2));
    }

    @Test
    void ambiguousProviderResultIsOutcomeUnknownNotFailure() {
        assertThat(proof(FROM_WHATSAPP, OutboxState.PROCESSED, attempt("whatsapp", 1, "UNKNOWN", 0, null)).outcome())
                .isEqualTo(DeliveryOutcome.OUTCOME_UNKNOWN);
    }

    @Test
    void parkedWithProviderAttemptLeftStartedIsOutcomeUnknown() {
        assertThat(proof(FROM_WHATSAPP, OutboxState.PARKED, attempt("whatsapp", 1, "STARTED", 0, null)).outcome())
                .isEqualTo(DeliveryOutcome.OUTCOME_UNKNOWN);
    }

    @Test
    void parkedWithInAppAttemptLeftStartedIsTerminalFailure() {
        assertThat(proof(FROM_IN_APP, OutboxState.PARKED, attempt("in-app", 1, "STARTED", 0, null)).outcome())
                .isEqualTo(DeliveryOutcome.FAILED);
    }

    @Test
    void providerAttemptStartedWhileQueuedIsPending() {
        assertThat(proof(FROM_WHATSAPP, OutboxState.QUEUED, attempt("whatsapp", 1, "STARTED", 0, null)).outcome())
                .isEqualTo(DeliveryOutcome.PENDING);
    }

    @Test
    void attemptInProgressIsPending() {
        assertThat(proof(FROM_IN_APP, OutboxState.QUEUED, attempt("in-app", 1, "STARTED", 0, null)).outcome())
                .isEqualTo(DeliveryOutcome.PENDING);
    }

    private static DeliveryProof proof(List<String> route, OutboxState state, NotificationDeliveryAttempt... attempts) {
        return DeliveryProof.from(route, new NotificationDispatch(EVENT, state, List.of(attempts)));
    }

    private static NotificationDeliveryAttempt attempt(
            String channel, int number, String status, int secondsAfterStart, Instant deliveredAt) {
        Instant attemptedAt = T0.plusSeconds(secondsAfterStart);
        return new NotificationDeliveryAttempt(
                EVENT, channel, number, status, attemptedAt, deliveredAt, attemptedAt.plusSeconds(1));
    }
}
