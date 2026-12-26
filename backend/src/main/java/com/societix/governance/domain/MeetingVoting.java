package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * A meeting's voter pool and, if the Secretary set one, its quorum (SOC-161). {@code version} is 0
 * until the Secretary sets them.
 */
public record MeetingVoting(VoterPool voterPool, Integer quorumRequired, long version, UUID updatedBy, Instant updatedAt) {

    public static final MeetingVoting DEFAULT = new MeetingVoting(VoterPool.ALL_OWNERS, null, 0, null, null);
}
