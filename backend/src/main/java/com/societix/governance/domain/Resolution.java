package com.societix.governance.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A motion put to a secret vote at a meeting whose voter roll is frozen (SOC-162). Its wording, options
 * and voting window never change; it can only close, once, and its tally is written when it closes.
 * The vote is secret from members, the committee and auditors, not from someone with full database access
 * (docs/api/e-voting.md, Trust model).
 */
public record Resolution(
        UUID id,
        UUID tenantId,
        UUID meetingId,
        String title,
        String body,
        List<String> options,
        Instant opensAt,
        Instant closesAt,
        Status status,
        UUID createdBy,
        Instant createdAt,
        String idempotencyKey,
        Instant closedAt,
        UUID closedBy,
        long version) {

    public enum Status { OPEN, CLOSED }

    public Resolution {
        options = List.copyOf(options);
    }

    public boolean acceptsBallotsAt(Instant now) {
        return status == Status.OPEN && !now.isBefore(opensAt) && now.isBefore(closesAt);
    }
}
