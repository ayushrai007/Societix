package com.societix.governance.api;

import com.societix.governance.domain.MeetingNotice;
import java.time.Instant;
import java.util.UUID;

/** A meeting notice as issued. */
public record NoticeResponse(
        UUID id,
        UUID meetingId,
        String title,
        String body,
        int requiredNoticeDays,
        int recipientCount,
        UUID issuedBy,
        Instant issuedAt) {

    static NoticeResponse from(MeetingNotice notice) {
        return new NoticeResponse(
                notice.id(),
                notice.meetingId(),
                notice.title(),
                notice.body(),
                notice.requiredNoticeDays(),
                notice.recipientCount(),
                notice.issuedBy(),
                notice.issuedAt());
    }
}
