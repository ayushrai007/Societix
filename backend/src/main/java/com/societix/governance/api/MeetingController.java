package com.societix.governance.api;

import com.societix.governance.internal.MeetingNoticeService;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SOC-160 general-meeting notices. The society is always the request's verified society (SOC-13);
 * the acting user is the token's {@code userId}. Only the Secretary schedules meetings and issues
 * notices; the committee and auditors read meetings and proof of delivery.
 */
@RestController
@RequestMapping("/api/v1/meetings")
public class MeetingController {

    private static final int MAX_PAGE_SIZE = 200;

    private final MeetingNoticeService meetings;

    public MeetingController(MeetingNoticeService meetings) {
        this.meetings = meetings;
    }

    @PostMapping
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public ResponseEntity<MeetingResponse> schedule(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody ScheduleMeetingRequest request) {
        MeetingNoticeService.Scheduled scheduled = meetings.schedule(
                RequestTenantContext.require(),
                GovernanceActor.userId(jwt),
                request.type(),
                request.title(),
                request.agenda(),
                request.venue(),
                request.scheduledAt(),
                idempotencyKey);
        MeetingResponse body = MeetingResponse.from(scheduled.meeting(), Optional.empty(), null);
        if (!scheduled.created()) {
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.created(URI.create("/api/v1/meetings/" + body.id())).body(body);
    }

    @GetMapping("/{meetingId}")
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public MeetingResponse get(@PathVariable UUID meetingId) {
        MeetingNoticeService.MeetingView view = meetings.meetingView(RequestTenantContext.require(), meetingId);
        return MeetingResponse.from(view.meeting(), view.notice(), view.delivery());
    }

    @PostMapping("/{meetingId}/notices")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public ResponseEntity<NoticeResponse> issueNotice(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID meetingId) {
        MeetingNoticeService.Issued issued =
                meetings.issueNotice(RequestTenantContext.require(), GovernanceActor.userId(jwt), meetingId);
        NoticeResponse body = NoticeResponse.from(issued.notice(), issued.delivery());
        if (!issued.created()) {
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.created(URI.create("/api/v1/meetings/" + meetingId + "/notices/proof")).body(body);
    }

    @GetMapping("/{meetingId}/notices/proof")
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public NoticeProofResponse proof(
            @PathVariable UUID meetingId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return NoticeProofResponse.from(meetings.proof(
                RequestTenantContext.require(), meetingId, page, Math.min(size, MAX_PAGE_SIZE)));
    }
}
