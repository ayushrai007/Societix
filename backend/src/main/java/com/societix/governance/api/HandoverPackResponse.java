package com.societix.governance.api;

import com.societix.governance.domain.HandoverPack;
import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** One handover pack version; {@code content} is omitted when versions are listed. */
public record HandoverPackResponse(
        UUID handoverId,
        int version,
        UUID generatedByMembershipId,
        Instant generatedAt,
        String contentSha256,
        JsonNode content) {

    static HandoverPackResponse from(HandoverPack pack) {
        return new HandoverPackResponse(
                pack.handoverId(),
                pack.version(),
                pack.generatedByMembershipId(),
                pack.generatedAt(),
                pack.contentSha256(),
                pack.content());
    }
}
