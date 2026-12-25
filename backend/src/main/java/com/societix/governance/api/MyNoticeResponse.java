package com.societix.governance.api;

import com.societix.governance.internal.NoticeService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** A general notice as one of its recipients sees it (SOC-166). */
public record MyNoticeResponse(
        UUID id,
        String kind,
        String title,
        String bodyHtml,
        LocalDate expiresOn,
        boolean expired,
        UUID correctsNoticeId,
        Instant publishedAt,
        Instant readAt) {

    static MyNoticeResponse from(NoticeService.ReceivedView view) {
        var notice = view.notice();
        return new MyNoticeResponse(notice.id(), notice.kind().name(), notice.title(), view.bodyHtml(),
                notice.expiresOn(), view.expired(), notice.correctsNoticeId(), notice.publishedAt(), view.readAt());
    }
}
