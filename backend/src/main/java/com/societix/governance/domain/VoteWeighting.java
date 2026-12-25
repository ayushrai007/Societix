package com.societix.governance.domain;

/** How a society counts votes (SOC-161). The Secretary sets it once for the society; the default is {@link #PER_FLAT}. */
public enum VoteWeighting {
    /** One vote per flat, cast by the flat's primary owner (or, in the residents pool, its first resident). */
    PER_FLAT,
    /** One vote per person in the pool. */
    PER_RESIDENT
}
