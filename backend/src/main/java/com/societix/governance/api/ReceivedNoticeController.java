package com.societix.governance.api;

import com.societix.governance.internal.MeetingNoticeService;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.tenancy.RequestTenantContext;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * SOC-160: a resident reads the meeting notices addressed to them, with the meeting's venue and agenda.
 * This is where the WhatsApp and SMS summary points ("under Notices"), so it covers every recipient
 * whichever channel delivered the notice. Access comes from the notice's recipient list, not from a
 * role: an owner or tenant sees only notices sent to them, and the committee-only meeting and proof
 * routes stay as they are. The society is the request's verified society and the resident is the
 * token's {@code userId}.
 */
@RestController
@RequestMapping("/api/v1/me/meeting-notices")
public class ReceivedNoticeController {

    private final MeetingNoticeService meetings;

    public ReceivedNoticeController(MeetingNoticeService meetings) {
        this.meetings = meetings;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public CursorPage<ReceivedNoticeResponse> list(@AuthenticationPrincipal Jwt jwt) {
        // The newest 100 notices in one page; nextCursor stays null until notices are paged.
        return new CursorPage<>(meetings.noticesSentTo(RequestTenantContext.require(), GovernanceActor.userId(jwt))
                .stream()
                .map(ReceivedNoticeResponse::from)
                .toList(), null);
    }

    @GetMapping("/{meetingId}")
    @PreAuthorize("isAuthenticated()")
    public ReceivedNoticeResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID meetingId) {
        return ReceivedNoticeResponse.from(
                meetings.noticeSentTo(RequestTenantContext.require(), GovernanceActor.userId(jwt), meetingId));
    }
}
