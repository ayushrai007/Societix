package com.societix.governance.domain;

import java.util.UUID;

/** One line of a frozen voter roll: the member who casts the vote, the flat it is for (if any), and its weight. */
public record VoterRollEntry(UUID id, UUID membershipId, UUID unitId, String unitLabel, int weight, boolean present) {}
