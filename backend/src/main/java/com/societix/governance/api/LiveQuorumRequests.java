package com.societix.governance.api;

import com.societix.governance.domain.VoteWeighting;
import com.societix.governance.domain.VoterPool;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/** Request bodies for SOC-161 live quorum. */
final class LiveQuorumRequests {

    private LiveQuorumRequests() {}

    /** The society's vote weighting; {@code expectedVersion} is 0 the first time. */
    record VotingPolicyRequest(@NotNull VoteWeighting voteWeighting, @NotNull @PositiveOrZero Long expectedVersion) {}

    /**
     * A meeting's voter pool and, optionally, its quorum in place of the default; {@code expectedVersion}
     * is 0 the first time.
     */
    record MeetingVotingRequest(
            @NotNull VoterPool voterPool,
            @Min(1) @Max(100000) Integer quorumRequired,
            @NotNull @PositiveOrZero Long expectedVersion) {}
}
