package com.societix.governance.api;

import com.societix.governance.domain.Notice;
import com.societix.governance.internal.NoticeService;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * General notices and circulars (SOC-166), in the request's verified society. The committee drafts
 * and the Secretary publishes and corrects.
 */
@RestController
@RequestMapping("/api/v1/notices")
public class NoticeController {

    private final NoticeService notices;
    private final IdempotentCommands idempotent;

    public NoticeController(NoticeService notices, IdempotentCommands idempotent) {
        this.notices = notices;
        this.idempotent = idempotent;
    }

    @PostMapping
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public ResponseEntity<GeneralNoticeResponse> draft(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody NoticeRequest request) {
        UUID society = RequestTenantContext.require();
        UUID user = GovernanceRequest.userId(jwt);
        return idempotent.run(society, "POST /api/v1/notices", idempotencyKey, List.of(user, request),
                GeneralNoticeResponse.class, () -> {
                    GeneralNoticeResponse response = GeneralNoticeResponse.from(notices.draft(society, user,
                            request.kind(), request.audience(), request.title(), request.bodyMarkdown(),
                            request.expiresOn()));
                    return ResponseEntity.created(URI.create("/api/v1/notices/" + response.id())).body(response);
                });
    }

    @PatchMapping("/{noticeId}")
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public GeneralNoticeResponse edit(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID noticeId, @Valid @RequestBody NoticeEditRequest request) {
        return GeneralNoticeResponse.from(notices.edit(RequestTenantContext.require(), GovernanceRequest.userId(jwt),
                noticeId, request.expectedVersion(), request.kind(), request.audience(), request.title(),
                request.bodyMarkdown(), request.expiresOn()));
    }

    @PostMapping("/{noticeId}/publish")
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ResponseEntity<GeneralNoticeResponse> publish(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID noticeId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody NoticePublishRequest request) {
        UUID society = RequestTenantContext.require();
        UUID user = GovernanceRequest.userId(jwt);
        return idempotent.run(society, "POST /api/v1/notices/{id}/publish", idempotencyKey,
                List.of(user, noticeId, request.expectedVersion()), GeneralNoticeResponse.class,
                () -> ResponseEntity.ok(GeneralNoticeResponse.from(
                        notices.publish(society, user, noticeId, request.expectedVersion()))));
    }

    @PostMapping("/{noticeId}/corrections")
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ResponseEntity<GeneralNoticeResponse> correct(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID noticeId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody NoticeCorrectionRequest request) {
        UUID society = RequestTenantContext.require();
        UUID user = GovernanceRequest.userId(jwt);
        return idempotent.run(society, "POST /api/v1/notices/{id}/corrections", idempotencyKey,
                List.of(user, noticeId, request), GeneralNoticeResponse.class, () -> {
                    GeneralNoticeResponse response = GeneralNoticeResponse.from(
                            notices.correct(society, user, noticeId, request.title(), request.bodyMarkdown()));
                    return ResponseEntity.created(URI.create("/api/v1/notices/" + response.id())).body(response);
                });
    }

    @GetMapping
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public GovernancePage<GeneralNoticeResponse> list(
            @RequestParam(required = false) Notice.Status status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        GovernanceRequest.requireValidPage(page, size);
        return GovernancePage.of(notices.page(RequestTenantContext.require(), status, page, size), page, size,
                GeneralNoticeResponse::from);
    }

    @GetMapping("/{noticeId}")
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public GeneralNoticeResponse get(@PathVariable UUID noticeId) {
        return GeneralNoticeResponse.from(notices.get(RequestTenantContext.require(), noticeId));
    }

    /** The notice's frozen recipients; {@code read=false} lists those who have not read it yet. */
    @GetMapping("/{noticeId}/recipients")
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public GovernancePage<NoticeRecipientResponse> recipients(
            @PathVariable UUID noticeId,
            @RequestParam(required = false) Boolean read,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        GovernanceRequest.requireValidPage(page, size);
        return GovernancePage.of(notices.recipients(RequestTenantContext.require(), noticeId, read, page, size),
                page, size, NoticeRecipientResponse::from);
    }
}
