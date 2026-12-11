package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * A scheduled general meeting. {@code requiredNoticeDays} is the society's notice period when the
 * meeting was scheduled; issuing the notice re-checks it against the period in force at that time.
 */
public record Meeting(
        UUID id,
        UUID tenantId,
        MeetingType type,
        String title,
        String agenda,
        String venue,
        Instant scheduledAt,
        int requiredNoticeDays,
        UUID scheduledBy,
        String idempotencyKey,
        Instant createdAt) {

    /** Whether a retried scheduling request asks for the same meeting. */
    public boolean sameRequest(MeetingType otherType, String otherTitle, String otherAgenda, String otherVenue,
            Instant otherScheduledAt) {
        return type == otherType
                && title.equals(otherTitle)
                && agenda.equals(otherAgenda)
                && venue.equals(otherVenue)
                && scheduledAt.equals(otherScheduledAt);
    }
}
