package com.societix.governance.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A motion put to a secret vote at a meeting whose voter roll is frozen (SOC-162). Its wording, options,
 * voting window, pass rule and quorum never change; it can only close, once, and its tally is written when
 * it closes. Every resolution is binding, so {@code passRule} is never null (decided 2026-12-26), and
 * {@code quorumRequired} is the meeting's frozen roll's quorum, copied when the resolution is put.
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
        long version,
        PassRule passRule,
        int quorumRequired) {

    public enum Status { OPEN, CLOSED }

    public Resolution {
        options = List.copyOf(options);
        java.util.Objects.requireNonNull(passRule, "every resolution has a pass rule");
    }

    public boolean acceptsBallotsAt(Instant now) {
        return status == Status.OPEN && !now.isBefore(opensAt) && now.isBefore(closesAt);
    }
}
