package com.societix.governance.api;

import com.societix.governance.internal.NoticeService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A general notice for the committee (SOC-166). {@code bodyHtml} is rendered from the allow-listed Markdown. */
public record GeneralNoticeResponse(
        UUID id,
        String kind,
        String audience,
        String title,
        String bodyMarkdown,
        String bodyHtml,
        LocalDate expiresOn,
        String status,
        long version,
        UUID correctsNoticeId,
        List<UUID> correctionIds,
        UUID createdByMembershipId,
        Instant createdAt,
        Instant updatedAt,
        UUID publishedByMembershipId,
        Instant publishedAt,
        Integer recipientCount) {

    static GeneralNoticeResponse from(NoticeService.View view) {
        var notice = view.notice();
        return new GeneralNoticeResponse(notice.id(), notice.kind().name(), notice.audience().name(), notice.title(),
                notice.bodyMarkdown(), view.bodyHtml(), notice.expiresOn(), notice.status().name(), notice.version(),
                notice.correctsNoticeId(), view.correctionIds(), notice.createdByMembershipId(), notice.createdAt(),
                notice.updatedAt(), notice.publishedByMembershipId(), notice.publishedAt(), notice.recipientCount());
    }
}
