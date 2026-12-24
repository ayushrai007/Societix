package com.societix.governance.api;

import com.societix.governance.internal.CommitteeHandoverService;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Committee handovers and their packs (SOC-164), always in the request's verified society.
 *
 * <p>Role checks here are the first gate; the service then checks the caller's seat: only the
 * outgoing committee generates, transfers or cancels, and only the incoming committee acknowledges.
 */
@RestController
@RequestMapping("/api/v1/committee-handovers")
public class CommitteeHandoverController {

    private final CommitteeHandoverService handovers;

    public CommitteeHandoverController(CommitteeHandoverService handovers) {
        this.handovers = handovers;
    }

    @PostMapping
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ResponseEntity<HandoverResponse> create(
            @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateHandoverRequest request) {
        HandoverResponse response = HandoverResponse.from(handovers.create(
                RequestTenantContext.require(),
                GovernanceRequest.userId(jwt),
                request.electedOn(),
                request.incomingSeats().stream().map(SeatBody::toSeat).toList(),
                request.signatoryPlan() == null
                        ? List.of()
                        : request.signatoryPlan().stream().map(CreateHandoverRequest.SignatoryPlanBody::toPlan).toList()));
        return ResponseEntity.created(URI.create("/api/v1/committee-handovers/" + response.id())).body(response);
    }

    @GetMapping
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public GovernancePage<HandoverResponse> list(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        GovernanceRequest.requireValidPage(page, size);
        return GovernancePage.of(
                handovers.page(RequestTenantContext.require(), page, size), page, size, HandoverResponse::from);
    }

    @GetMapping("/{handoverId}")
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public HandoverResponse get(@PathVariable UUID handoverId) {
        return HandoverResponse.from(handovers.get(RequestTenantContext.require(), handoverId));
    }

    @PostMapping("/{handoverId}/packs")
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public ResponseEntity<HandoverPackResponse> generatePack(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID handoverId) {
        HandoverPackResponse response = HandoverPackResponse.from(
                handovers.generatePack(RequestTenantContext.require(), GovernanceRequest.userId(jwt), handoverId));
        return ResponseEntity.created(URI.create(
                        "/api/v1/committee-handovers/" + handoverId + "/packs/" + response.version()))
                .body(response);
    }

    @GetMapping("/{handoverId}/packs")
    @PreAuthorize(GovernanceRequest.RESIDENTS_COMMITTEE_OR_AUDITOR)
    public CursorPage<HandoverPackResponse> packVersions(
            @AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID handoverId) {
        // A handover has few pack versions, so they come in one page.
        return new CursorPage<>(handovers.packVersions(
                        RequestTenantContext.require(),
                        GovernanceRequest.userId(jwt),
                        handoverId,
                        GovernanceRequest.has(authentication, Role.AUDITOR))
                .stream()
                .map(HandoverPackResponse::from)
                .toList(), null);
    }

    @GetMapping("/{handoverId}/packs/latest")
    @PreAuthorize(GovernanceRequest.RESIDENTS_COMMITTEE_OR_AUDITOR)
    public HandoverPackResponse latestPack(
            @AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID handoverId) {
        return readPack(jwt, authentication, handoverId, null);
    }

    @GetMapping("/{handoverId}/packs/{version}")
    @PreAuthorize(GovernanceRequest.RESIDENTS_COMMITTEE_OR_AUDITOR)
    public HandoverPackResponse pack(
            @AuthenticationPrincipal Jwt jwt,
            Authentication authentication,
            @PathVariable UUID handoverId,
            @PathVariable int version) {
        return readPack(jwt, authentication, handoverId, version);
    }

    /**
     * Only the outgoing committee's secretary can transfer; the service checks that by seat. A retry
     * after the transfer is open to the members of either committee whatever their roles are now, because
     * the transfer itself took the departing secretary's role away.
     */
    @PostMapping("/{handoverId}/transfer")
    @PreAuthorize("isAuthenticated()")
    public HandoverResponse transfer(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID handoverId,
            @Valid @RequestBody TransferHandoverRequest request) {
        return HandoverResponse.from(handovers.transfer(
                RequestTenantContext.require(), GovernanceRequest.userId(jwt), handoverId, request.packVersion()));
    }

    @PostMapping("/{handoverId}/cancel")
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public HandoverResponse cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID handoverId) {
        return HandoverResponse.from(
                handovers.cancel(RequestTenantContext.require(), GovernanceRequest.userId(jwt), handoverId));
    }

    @PostMapping("/{handoverId}/acknowledgements")
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public HandoverResponse acknowledge(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID handoverId) {
        return HandoverResponse.from(
                handovers.acknowledge(RequestTenantContext.require(), GovernanceRequest.userId(jwt), handoverId));
    }

    private HandoverPackResponse readPack(Jwt jwt, Authentication authentication, UUID handoverId, Integer version) {
        return HandoverPackResponse.from(handovers.readPack(
                RequestTenantContext.require(),
                GovernanceRequest.userId(jwt),
                handoverId,
                version,
                GovernanceRequest.has(authentication, Role.AUDITOR)));
    }
}
