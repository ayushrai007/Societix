package com.societix.platform.notification;

import java.time.Instant;
import java.util.UUID;

/**
 * One SOC-31 channel attempt for a notification event, as logged in
 * {@code notification_delivery_attempt}. {@code status} is one of {@code STARTED}, {@code FAILED},
 * {@code RETRYABLE}, {@code SENT}, {@code DELIVERED} or {@code UNKNOWN}; {@code deliveredAt} is set
 * only for {@code DELIVERED}; {@code updatedAt} is when the status last changed. A channel whose latest
 * attempt is {@code RETRYABLE} at {@link #MAX_ATTEMPTS_PER_CHANNEL} is not retried again.
 */
public record NotificationDeliveryAttempt(
        UUID eventId,
        String channelKey,
        int attemptNumber,
        String status,
        Instant attemptedAt,
        Instant deliveredAt,
        Instant updatedAt) {

    public static final int MAX_ATTEMPTS_PER_CHANNEL = 3;
}
