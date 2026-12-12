package com.societix.governance.api;

import com.societix.governance.domain.DeliveryProof;
import com.societix.governance.domain.MeetingNotice;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A meeting notice as issued. {@code delivery} counts recipients by current delivery outcome, so a
 * repeated issue request shows recipients the notice has not reached instead of hiding them.
 */
public record NoticeResponse(
        UUID id,
        UUID meetingId,
        String title,
        String body,
        int requiredNoticeDays,
        int recipientCount,
        UUID issuedBy,
        Instant issuedAt,
        Map<DeliveryProof.DeliveryOutcome, Integer> delivery) {

    static NoticeResponse from(MeetingNotice notice, Map<DeliveryProof.DeliveryOutcome, Integer> delivery) {
        return new NoticeResponse(
                notice.id(),
                notice.meetingId(),
                notice.title(),
                notice.body(),
                notice.requiredNoticeDays(),
                notice.recipientCount(),
                notice.issuedBy(),
                notice.issuedAt(),
                delivery);
    }
}
