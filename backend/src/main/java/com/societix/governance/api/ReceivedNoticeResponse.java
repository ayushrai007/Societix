package com.societix.governance.api;

import com.societix.governance.domain.MeetingType;
import com.societix.governance.internal.MeetingNoticeService;
import java.time.Instant;
import java.util.UUID;

/**
 * A meeting notice as its recipient reads it: the notice text exactly as issued, plus the meeting's
 * type, title, date, venue and agenda. It carries no delivery data and no other resident's data.
 */
public record ReceivedNoticeResponse(
        UUID noticeId,
        UUID meetingId,
        MeetingType meetingType,
        String meetingTitle,
        Instant scheduledAt,
        String venue,
        String agenda,
        String title,
        String body,
        int requiredNoticeDays,
        Instant issuedAt) {

    static ReceivedNoticeResponse from(MeetingNoticeService.ReceivedNotice received) {
        return new ReceivedNoticeResponse(
                received.notice().id(),
                received.meeting().id(),
                received.meeting().type(),
                received.meeting().title(),
                received.meeting().scheduledAt(),
                received.meeting().venue(),
                received.meeting().agenda(),
                received.notice().title(),
                received.notice().body(),
                received.notice().requiredNoticeDays(),
                received.notice().issuedAt());
    }
}
