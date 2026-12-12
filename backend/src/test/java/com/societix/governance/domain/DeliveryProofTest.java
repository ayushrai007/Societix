package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.governance.domain.DeliveryProof.DeliveryOutcome;
import com.societix.platform.notification.NotificationDeliveryAttempt;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** SOC-160 AC2 unit coverage: the proof outcome derived from SOC-31's attempt log. */
class DeliveryProofTest {

    private static final UUID EVENT = UUID.randomUUID();
    private static final Instant T0 = Instant.parse("2026-12-01T04:30:00Z");

    @Test
    void noAttemptYetIsPending() {
        DeliveryProof proof = DeliveryProof.from(List.of());

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.PENDING);
        assertThat(proof.channel()).isNull();
        assertThat(proof.attempts()).isEmpty();
    }

    @Test
    void confirmedDeliveryRecordsChannelAndDeliveryTime() {
        Instant deliveredAt = T0.plusSeconds(5);
        DeliveryProof proof = DeliveryProof.from(List.of(attempt("in-app", 1, "DELIVERED", 0, deliveredAt)));

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.DELIVERED);
        assertThat(proof.channel()).isEqualTo("in-app");
        assertThat(proof.at()).isEqualTo(deliveredAt);
    }

    @Test
    void providerAcceptanceAfterAFailedRungIsSentOnTheFallbackChannel() {
        DeliveryProof proof = DeliveryProof.from(List.of(
                attempt("sms", 1, "SENT", 10, null),
                attempt("whatsapp", 1, "FAILED", 0, null)));

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.SENT);
        assertThat(proof.channel()).isEqualTo("sms");
        assertThat(proof.at()).isEqualTo(T0.plusSeconds(11));
        assertThat(proof.attempts()).extracting(NotificationDeliveryAttempt::channelKey)
                .containsExactly("whatsapp", "sms");
    }

    @Test
    void deliveryConfirmationOutranksAnEarlierSend() {
        DeliveryProof proof = DeliveryProof.from(List.of(
                attempt("whatsapp", 1, "DELIVERED", 0, T0.plusSeconds(60))));

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.DELIVERED);
        assertThat(proof.channel()).isEqualTo("whatsapp");
    }

    @Test
    void ambiguousProviderResultIsOutcomeUnknown() {
        assertThat(DeliveryProof.from(List.of(attempt("whatsapp", 1, "UNKNOWN", 0, null))).outcome())
                .isEqualTo(DeliveryOutcome.OUTCOME_UNKNOWN);
    }

    @Test
    void everyDefiniteFailureIsFailedAndRetryableIsStillPending() {
        assertThat(DeliveryProof.from(List.of(
                                attempt("whatsapp", 1, "FAILED", 0, null), attempt("sms", 1, "FAILED", 1, null)))
                        .outcome())
                .isEqualTo(DeliveryOutcome.FAILED);
        assertThat(DeliveryProof.from(List.of(
                                attempt("whatsapp", 1, "RETRYABLE", 0, null), attempt("sms", 1, "FAILED", 1, null)))
                        .outcome())
                .isEqualTo(DeliveryOutcome.PENDING);
        assertThat(DeliveryProof.from(List.of(attempt("in-app", 1, "STARTED", 0, null))).outcome())
                .isEqualTo(DeliveryOutcome.PENDING);
    }

    @Test
    void retriesExhaustedOnOneChannelAndAFailureOnTheOtherIsFailed() {
        DeliveryProof proof = DeliveryProof.from(List.of(
                attempt("whatsapp", 1, "RETRYABLE", 0, null),
                attempt("sms", 1, "FAILED", 1, null),
                attempt("whatsapp", 2, "RETRYABLE", 30, null),
                attempt("whatsapp", 3, "RETRYABLE", 60, null)));

        assertThat(proof.outcome()).isEqualTo(DeliveryOutcome.FAILED);
        assertThat(proof.attempts()).hasSize(4);
    }

    @Test
    void retryableBelowTheCapAlongsideAFailureIsStillPending() {
        assertThat(DeliveryProof.from(List.of(
                                attempt("whatsapp", 1, "RETRYABLE", 0, null), attempt("sms", 1, "FAILED", 1, null)))
                        .outcome())
                .isEqualTo(DeliveryOutcome.PENDING);
    }

    private static NotificationDeliveryAttempt attempt(
            String channel, int number, String status, int secondsAfterStart, Instant deliveredAt) {
        Instant attemptedAt = T0.plusSeconds(secondsAfterStart);
        return new NotificationDeliveryAttempt(
                EVENT, channel, number, status, attemptedAt, deliveredAt, attemptedAt.plusSeconds(1));
    }
}
