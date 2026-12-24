package com.societix.governance.api;

import com.societix.governance.domain.DeliveryProof;
import com.societix.governance.domain.Meeting;
import com.societix.governance.domain.MeetingNotice;
import com.societix.governance.domain.MeetingType;
import com.societix.governance.domain.NoticePeriod;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * A scheduled meeting. {@code latestNoticeDate} is the last IST date its notice can be issued under
 * the notice period it was scheduled with; {@code notice} is null until the notice is issued.
 */
public record MeetingResponse(
        UUID id,
        MeetingType type,
        String title,
        String agenda,
        String venue,
        Instant scheduledAt,
        int requiredNoticeDays,
        LocalDate latestNoticeDate,
        UUID scheduledBy,
        Instant createdAt,
        NoticeResponse notice) {

    static MeetingResponse from(
            Meeting meeting,
            Optional<MeetingNotice> notice,
            Map<DeliveryProof.DeliveryOutcome, Integer> delivery) {
        return new MeetingResponse(
                meeting.id(),
                meeting.type(),
                meeting.title(),
                meeting.agenda(),
                meeting.venue(),
                meeting.scheduledAt(),
                meeting.requiredNoticeDays(),
                meeting.scheduledAt()
                        .atZone(NoticePeriod.SOCIETY_ZONE)
                        .toLocalDate()
                        .minusDays(meeting.requiredNoticeDays() + 1L),
                meeting.scheduledBy(),
                meeting.createdAt(),
                notice.map(issued -> NoticeResponse.from(issued, delivery)).orElse(null));
    }
}
