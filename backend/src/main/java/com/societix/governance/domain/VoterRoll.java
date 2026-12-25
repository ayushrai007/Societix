package com.societix.governance.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** A meeting's voter roll as frozen when its notice was issued (SOC-161). */
public record VoterRoll(
        UUID meetingId,
        LocalDate recordDate,
        VoterPool voterPool,
        VoteWeighting voteWeighting,
        int totalWeight,
        int quorumRequired,
        QuorumRule quorumRule,
        Instant frozenAt,
        UUID frozenBy) {}
