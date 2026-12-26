package com.societix.governance.api;

import com.societix.governance.internal.NoticeService;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.tenancy.RequestTenantContext;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The general notices sent to the caller (SOC-166). A notice they were not sent is not found. */
@RestController
@RequestMapping("/api/v1/me/notices")
public class MyNoticeController {

    private final NoticeService notices;

    public MyNoticeController(NoticeService notices) {
        this.notices = notices;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public CursorPage<MyNoticeResponse> list(@AuthenticationPrincipal Jwt jwt) {
        // The newest 100 in one page; nextCursor stays null until notices are paged (SOC-50).
        return new CursorPage<>(notices.sentTo(RequestTenantContext.require(), GovernanceActor.userId(jwt)).stream()
                .map(MyNoticeResponse::from)
                .toList(), null);
    }

    @GetMapping("/{noticeId}")
    @PreAuthorize("isAuthenticated()")
    public MyNoticeResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID noticeId) {
        return MyNoticeResponse.from(notices.sentTo(RequestTenantContext.require(), GovernanceActor.userId(jwt), noticeId));
    }

    /** Marks the notice read; reading it again keeps the first time. */
    @PostMapping("/{noticeId}/read")
    @PreAuthorize("isAuthenticated()")
    public MyNoticeResponse read(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID noticeId) {
        return MyNoticeResponse.from(notices.markRead(RequestTenantContext.require(), GovernanceActor.userId(jwt), noticeId));
    }
}
