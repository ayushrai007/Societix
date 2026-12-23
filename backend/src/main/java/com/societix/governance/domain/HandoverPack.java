package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * One immutable version of a handover pack. {@code contentSha256} is the SHA-256 of the stored
 * document's text, so a reader can check that the version was not altered after it was generated.
 */
public record HandoverPack(
        UUID id,
        UUID handoverId,
        int version,
        UUID generatedByMembershipId,
        Instant generatedAt,
        String contentSha256,
        JsonNode content) {}
