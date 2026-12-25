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

    /**
     * A failed WhatsApp callback creates one SMS fallback outbox row. Its attempts keep the original
     * notification ID, so delivery reports use the fallback's state once it has been queued.
     */
    public static final String FALLBACK_JOIN_SQL =
            """
            LEFT JOIN outbox fallback ON fallback.tenant_id = outbox.tenant_id
                AND fallback.event_type = 'notification.sms-fallback.requested'
                AND fallback.payload->>'notificationEventId' = outbox.id::text
            """;

    /** Shared by the detailed and aggregate delivery reports. */
    public static final String OUTBOX_STATE_SQL =
            """
            CASE WHEN fallback.id IS NOT NULL THEN
                     CASE WHEN fallback.processed_at IS NOT NULL THEN 'PROCESSED'
                          WHEN fallback.failed_at IS NOT NULL THEN 'PARKED' ELSE 'QUEUED' END
                 WHEN outbox.processed_at IS NOT NULL THEN 'PROCESSED'
                 WHEN outbox.failed_at IS NOT NULL THEN 'PARKED'
                 ELSE 'QUEUED' END
            """;

    public enum OutboxState {
        QUEUED,
        PROCESSED,
        PARKED
    }
}
