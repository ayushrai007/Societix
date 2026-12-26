package com.societix.governance.api;

import com.societix.governance.api.LiveQuorumRequests.MeetingVotingRequest;
import com.societix.governance.api.LiveQuorumRequests.VotingPolicyRequest;
import com.societix.governance.api.LiveQuorumResponses.MeetingVotingResponse;
import com.societix.governance.api.LiveQuorumResponses.QuorumResponse;
import com.societix.governance.api.LiveQuorumResponses.VoterRollEntryResponse;
import com.societix.governance.api.LiveQuorumResponses.VotingPolicyResponse;
import com.societix.governance.internal.LiveQuorumService;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SOC-161 live quorum. The Secretary sets the society's vote weighting and each meeting's voter pool;
 * the roll is frozen when the meeting's notice is issued; the committee records attendance at the
 * meeting and reads the live count.
 */
@RestController
@RequestMapping("/api/v1")
public class LiveQuorumController {

    private static final String SECRETARY = "hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())";
    private static final String COMMITTEE = "hasAnyRole("
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name())";

    private final LiveQuorumService quorum;

    public LiveQuorumController(LiveQuorumService quorum) {
        this.quorum = quorum;
    }

    @GetMapping("/governance/voting-policy")
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public VotingPolicyResponse policy() {
        return VotingPolicyResponse.from(quorum.policy(RequestTenantContext.require()));
    }

    @PutMapping("/governance/voting-policy")
    @PreAuthorize(SECRETARY)
    public VotingPolicyResponse setPolicy(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody VotingPolicyRequest request) {
        return VotingPolicyResponse.from(quorum.setPolicy(
                RequestTenantContext.require(), GovernanceActor.userId(jwt), request.voteWeighting(), request.expectedVersion()));
    }

    @GetMapping("/meetings/{meetingId}/voting")
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public MeetingVotingResponse voting(@PathVariable UUID meetingId) {
        return MeetingVotingResponse.from(quorum.setup(RequestTenantContext.require(), meetingId));
    }

    @PutMapping("/meetings/{meetingId}/voting")
    @PreAuthorize(SECRETARY)
    public MeetingVotingResponse setVoting(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID meetingId, @Valid @RequestBody MeetingVotingRequest request) {
        return MeetingVotingResponse.from(quorum.setVoting(
                RequestTenantContext.require(),
                GovernanceActor.userId(jwt),
                meetingId,
                request.voterPool(),
                request.quorumRequired(),
                request.expectedVersion()));
    }

    @GetMapping("/meetings/{meetingId}/quorum")
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public QuorumResponse liveQuorum(@PathVariable UUID meetingId) {
        return QuorumResponse.from(quorum.quorum(RequestTenantContext.require(), meetingId));
    }

    @GetMapping("/meetings/{meetingId}/voter-roll")
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public CursorPage<VoterRollEntryResponse> roll(
            @PathVariable UUID meetingId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return quorum.roll(RequestTenantContext.require(), meetingId, Cursors.decode(cursor), Cursors.limit(limit))
                .map(VoterRollEntryResponse::from);
    }

    /**
     * Freezes the roll of a meeting whose notice was issued before live quorum (V48), with today as the
     * record date. Not versioned: a meeting's roll is frozen once, and a second freeze returns 409.
     */
    @PostMapping("/meetings/{meetingId}/voter-roll/freeze")
    @PreAuthorize(SECRETARY)
    public QuorumResponse freezeRoll(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID meetingId) {
        return QuorumResponse.from(quorum.freezeAfterNotice(
                RequestTenantContext.require(), GovernanceActor.userId(jwt), meetingId));
    }

    /** Records the member as present. Not versioned: checking in someone already present changes nothing. */
    @PutMapping("/meetings/{meetingId}/attendance/{membershipId}")
    @PreAuthorize(COMMITTEE)
    public QuorumResponse checkIn(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID meetingId, @PathVariable UUID membershipId) {
        return QuorumResponse.from(quorum.checkIn(
                RequestTenantContext.require(), GovernanceActor.userId(jwt), meetingId, membershipId));
    }

    /** Records that the member left. Not versioned: checking out someone not present changes nothing. */
    @DeleteMapping("/meetings/{meetingId}/attendance/{membershipId}")
    @PreAuthorize(COMMITTEE)
    public QuorumResponse checkOut(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID meetingId, @PathVariable UUID membershipId) {
        return QuorumResponse.from(quorum.checkOut(
                RequestTenantContext.require(), GovernanceActor.userId(jwt), meetingId, membershipId));
    }
}
