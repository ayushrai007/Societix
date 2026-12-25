package com.societix.governance.api;

import com.societix.governance.domain.CommitteeDelegation;
import com.societix.governance.internal.CommitteeDelegationService;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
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

/** The sitting committee's roster and leave cover (SOC-169), in the request's verified society. */
@RestController
@RequestMapping("/api/v1/committee")
public class CommitteeController {

    private static final ZoneId SOCIETY_ZONE = ZoneId.of("Asia/Kolkata");

    private final CommitteeDelegationService delegations;
    private final IdempotentCommands idempotent;

    public CommitteeController(CommitteeDelegationService delegations, IdempotentCommands idempotent) {
        this.delegations = delegations;
        this.idempotent = idempotent;
    }

    /** Every member may read who sits on the committee, under which post title, and who covers today. */
    @GetMapping
    @PreAuthorize(GovernanceRequest.RESIDENTS_COMMITTEE_OR_AUDITOR)
    public CommitteeRosterResponse roster() {
        UUID society = RequestTenantContext.require();
        LocalDate today = LocalDate.now(SOCIETY_ZONE);
        return delegations.sittingCommittee(society)
                .map(term -> new CommitteeRosterResponse(
                        term.id(),
                        term.startsOn(),
                        term.seats().stream()
                                .map(seat -> new CommitteeRosterResponse.Seat(
                                        seat.membershipId(), seat.role().name(), seat.postTitle()))
                                .toList(),
                        delegations.coverOn(society, term.id(), today).stream()
                                .map(delegation -> new CommitteeRosterResponse.Cover(
                                        delegation.delegatorMembershipId(), delegation.delegateMembershipId(),
                                        delegation.role().name(), delegation.endsOn()))
                                .toList()))
                .orElse(new CommitteeRosterResponse(null, null, List.of(), List.of()));
    }

    @PostMapping("/delegations")
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ResponseEntity<DelegationResponse> delegate(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody DelegationRequest request) {
        UUID society = RequestTenantContext.require();
        UUID user = GovernanceRequest.userId(jwt);
        return idempotent.run(society, "POST /api/v1/committee/delegations", idempotencyKey,
                List.of(user, request), DelegationResponse.class, () -> {
                    CommitteeDelegation delegation = delegations.delegate(
                            society, user, request.delegatorMembershipId(), request.delegateMembershipId(),
                            request.role(), request.startsOn(), request.endsOn(), request.reason());
                    return ResponseEntity.created(URI.create("/api/v1/committee/delegations/" + delegation.id()))
                            .body(DelegationResponse.from(delegation, LocalDate.now(SOCIETY_ZONE)));
                });
    }

    @GetMapping("/delegations")
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public GovernancePage<DelegationResponse> delegations(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        GovernanceRequest.requireValidPage(page, size);
        LocalDate today = LocalDate.now(SOCIETY_ZONE);
        return GovernancePage.of(delegations.page(RequestTenantContext.require(), page, size), page, size,
                delegation -> DelegationResponse.from(delegation, today));
    }

    @GetMapping("/delegations/{delegationId}")
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public DelegationResponse delegation(@PathVariable UUID delegationId) {
        return DelegationResponse.from(
                delegations.get(RequestTenantContext.require(), delegationId), LocalDate.now(SOCIETY_ZONE));
    }

    /** Ends leave cover early; ending it again returns it as it is. */
    @PostMapping("/delegations/{delegationId}/revoke")
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public DelegationResponse revoke(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID delegationId) {
        return DelegationResponse.from(
                delegations.revoke(RequestTenantContext.require(), GovernanceRequest.userId(jwt), delegationId),
                LocalDate.now(SOCIETY_ZONE));
    }
}
