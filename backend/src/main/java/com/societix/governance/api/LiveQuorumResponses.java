package com.societix.governance.api;

import com.societix.governance.domain.MeetingType;
import com.societix.governance.domain.QuorumRule;
import com.societix.governance.domain.QuorumWarning;
import com.societix.governance.domain.VoteWeighting;
import com.societix.governance.domain.VoterPool;
import com.societix.governance.domain.VoterRoll;
import com.societix.governance.domain.VoterRollEntry;
import com.societix.governance.domain.VotingPolicy;
import com.societix.governance.internal.LiveQuorumService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Response bodies for SOC-161 live quorum. */
final class LiveQuorumResponses {

    private LiveQuorumResponses() {}

    record VotingPolicyResponse(VoteWeighting voteWeighting, long version, UUID updatedBy, Instant updatedAt) {
        static VotingPolicyResponse from(VotingPolicy policy) {
            return new VotingPolicyResponse(policy.voteWeighting(), policy.version(), policy.updatedBy(), policy.updatedAt());
        }
    }

    /**
     * A meeting's voting set-up. Once the notice is issued, {@code rollFrozen} is true and the pool is the
     * roll's. {@code rollFreezeRequired} is true for a meeting noticed before V48 whose roll the Secretary
     * has not frozen yet. {@code tenantsIncluded} is the label the app shows on the meeting and its results.
     */
    record MeetingVotingResponse(
            UUID meetingId,
            MeetingType meetingType,
            VoterPool voterPool,
            Integer quorumRequired,
            long version,
            boolean tenantsIncluded,
            boolean rollFrozen,
            boolean rollFreezeRequired,
            List<QuorumWarning> warnings) {
        static MeetingVotingResponse from(LiveQuorumService.Setup setup) {
            VoterPool pool = setup.roll().map(VoterRoll::voterPool).orElse(setup.voting().voterPool());
            return new MeetingVotingResponse(
                    setup.meeting().id(),
                    setup.meeting().type(),
                    pool,
                    setup.roll().map(VoterRoll::quorumRequired).orElse(setup.voting().quorumRequired()),
                    setup.voting().version(),
                    pool.includesTenants(),
                    setup.roll().isPresent(),
                    setup.freezeRequired(),
                    setup.warnings());
        }
    }

    /**
     * The live quorum count for a meeting whose roll is frozen. {@code frozenAfterNotice} is true when the
     * Secretary froze the roll after a notice issued before V48; its record date is the day it was frozen.
     */
    record QuorumResponse(
            UUID meetingId,
            VoterPool voterPool,
            VoteWeighting voteWeighting,
            boolean tenantsIncluded,
            LocalDate recordDate,
            boolean frozenAfterNotice,
            int totalWeight,
            int quorumRequired,
            QuorumRule quorumRule,
            int presentWeight,
            int presentMembers,
            boolean quorumMet,
            List<QuorumWarning> warnings) {
        static QuorumResponse from(LiveQuorumService.Quorum quorum) {
            VoterRoll roll = quorum.roll();
            return new QuorumResponse(
                    roll.meetingId(),
                    roll.voterPool(),
                    roll.voteWeighting(),
                    roll.voterPool().includesTenants(),
                    roll.recordDate(),
                    roll.frozenAfterNotice(),
                    roll.totalWeight(),
                    roll.quorumRequired(),
                    roll.quorumRule(),
                    quorum.presentWeight(),
                    quorum.presentMembers(),
                    quorum.met(),
                    quorum.warnings());
        }
    }

    /** One line of the frozen roll; {@code unitId} and {@code unitLabel} are null for a vote per person. */
    record VoterRollEntryResponse(UUID membershipId, UUID unitId, String unitLabel, int weight, boolean present) {
        static VoterRollEntryResponse from(VoterRollEntry entry) {
            return new VoterRollEntryResponse(
                    entry.membershipId(), entry.unitId(), entry.unitLabel(), entry.weight(), entry.present());
        }
    }
}
