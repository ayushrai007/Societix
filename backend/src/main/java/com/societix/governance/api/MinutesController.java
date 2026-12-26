package com.societix.governance.api;

import com.societix.governance.api.MinutesRequests.Circulate;
import com.societix.governance.api.MinutesRequests.Confirm;
import com.societix.governance.api.MinutesRequests.NameConfirmers;
import com.societix.governance.api.MinutesRequests.SaveRevision;
import com.societix.governance.api.MinutesResponses.MinutesResponse;
import com.societix.governance.api.MinutesResponses.RevisionList;
import com.societix.governance.api.MinutesResponses.RevisionResponse;
import com.societix.governance.internal.MinutesService;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.paging.Cursors;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Meeting minutes (SOC-168), in the request's verified society. The Secretary writes revisions,
 * circulates them and names who may confirm them; a named committee member, or the Secretary when no one
 * is named, records their confirmation. The committee and the auditor read every revision. Members read
 * circulated minutes as a notice and confirmed minutes as a document.
 */
@RestController
@RequestMapping("/api/v1/meetings/{meetingId}/minutes")
public class MinutesController {

    private final MinutesService minutes;
    private final IdempotentCommands idempotent;

    public MinutesController(MinutesService minutes, IdempotentCommands idempotent) {
        this.minutes = minutes;
        this.idempotent = idempotent;
    }

    @GetMapping
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public MinutesResponse get(@PathVariable UUID meetingId) {
        return MinutesResponse.from(minutes.get(RequestTenantContext.require(), meetingId));
    }

    @GetMapping("/revisions")
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public RevisionList revisions(
            @PathVariable UUID meetingId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return RevisionList.from(minutes.revisions(RequestTenantContext.require(), meetingId, cursor,
                Cursors.limit(limit)));
    }

    @GetMapping("/revisions/{revision}")
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public RevisionResponse revision(@PathVariable UUID meetingId, @PathVariable long revision) {
        return RevisionResponse.from(minutes.revision(RequestTenantContext.require(), meetingId, revision));
    }

    /** Saves the next revision; the meeting's first revision creates its minutes. */
    @PostMapping("/revisions")
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ResponseEntity<MinutesResponse> revise(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID meetingId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody SaveRevision request) {
        UUID society = RequestTenantContext.require();
        UUID user = GovernanceRequest.userId(jwt);
        return idempotent.run(society, "POST /api/v1/meetings/{id}/minutes/revisions", idempotencyKey,
                List.of(user, meetingId, request), MinutesResponse.class, () -> {
                    MinutesResponse response = MinutesResponse.from(minutes.revise(society, user, meetingId,
                            request.expectedVersion(), request.bodyMarkdown(), request.note()));
                    return ResponseEntity.created(URI.create("/api/v1/meetings/" + meetingId
                            + "/minutes/revisions/" + response.current().revision())).body(response);
                });
    }

    @PostMapping("/circulate")
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ResponseEntity<MinutesResponse> circulate(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID meetingId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody Circulate request) {
        UUID society = RequestTenantContext.require();
        UUID user = GovernanceRequest.userId(jwt);
        return idempotent.run(society, "POST /api/v1/meetings/{id}/minutes/circulate", idempotencyKey,
                List.of(user, meetingId, request), MinutesResponse.class,
                () -> ResponseEntity.ok(MinutesResponse.from(
                        minutes.circulate(society, user, meetingId, request.expectedVersion()))));
    }

    /** Names who may confirm these minutes in place of the society's default, while they are a draft. */
    @PutMapping("/confirmers")
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public MinutesResponse nameConfirmers(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID meetingId,
            @Valid @RequestBody NameConfirmers request) {
        return MinutesResponse.from(minutes.nameConfirmers(RequestTenantContext.require(), GovernanceRequest.userId(jwt),
                meetingId, request.expectedVersion(), request.membershipIds()));
    }

    /** Any committee role reaches the service, which allows only the members the minutes name. */
    @PostMapping("/confirm")
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public ResponseEntity<MinutesResponse> confirm(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID meetingId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody Confirm request) {
        UUID society = RequestTenantContext.require();
        UUID user = GovernanceRequest.userId(jwt);
        return idempotent.run(society, "POST /api/v1/meetings/{id}/minutes/confirm", idempotencyKey,
                List.of(user, meetingId, request), MinutesResponse.class,
                () -> ResponseEntity.ok(MinutesResponse.from(minutes.confirm(society, user, meetingId,
                        request.expectedVersion(), request.confirmingMeetingId()))));
    }
}
