package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/** The society's vote weighting (SOC-161). {@code version} is 0 and the actor null until the Secretary sets it. */
public record VotingPolicy(VoteWeighting voteWeighting, long version, UUID updatedBy, Instant updatedAt) {

    public static final VotingPolicy DEFAULT = new VotingPolicy(VoteWeighting.PER_FLAT, 0, null, null);
}
