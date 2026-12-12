package com.societix.platform.notification;

import java.util.List;
import java.util.UUID;

/**
 * The dispatch state of one notification event: where its outbox row stands, plus every SOC-31 channel
 * attempt logged for it (oldest first).
 *
 * @param outboxState {@code QUEUED} while the outbox will still process or retry it, {@code PROCESSED}
 *     once the handler finished, {@code PARKED} once the outbox gave up after exhausting its retries
 *     (no further attempt will be made)
 */
public record NotificationDispatch(UUID eventId, OutboxState outboxState, List<NotificationDeliveryAttempt> attempts) {

    public enum OutboxState {
        QUEUED,
        PROCESSED,
        PARKED
    }
}
