package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/** A refused cast, kept as evidence (SOC-162). It names who tried and why, never a choice. */
public record BallotRejection(
        UUID id,
        UUID resolutionId,
        UUID identityId,
        UUID membershipId,
        UUID requestedUnitId,
        Reason reason,
        Instant attemptedAt) {

    public enum Reason {
        /** The caller has no approved membership in the society. */
        NOT_A_MEMBER,
        /** The caller's membership has no line, or no line for the unit named, on the meeting's frozen roll. */
        NOT_ON_ROLL,
        /** The roll line already voted on this resolution. */
        ALREADY_VOTED,
        /** Before the window opens, after it ends, or once the resolution is closed. */
        VOTING_NOT_OPEN
    }
}
