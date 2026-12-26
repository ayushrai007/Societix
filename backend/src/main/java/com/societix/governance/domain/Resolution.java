package com.societix.governance.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A motion put to a secret vote at a meeting whose voter roll is frozen (SOC-162). Its wording, options,
 * voting window, pass rule and quorum never change; it can only close, once, and its tally is written when
 * it closes. Every resolution is binding, so it has a {@code passRule} (decided 2026-12-26), and
 * {@code quorumRequired} is the meeting's frozen roll's quorum, copied when the resolution is put.
 *
 * <p>The one exception is a resolution put before V66 added pass rules, marked {@code beforePassRules} by that
 * migration and never by the application: it was put without a rule, so {@code passRule} and
 * {@code quorumRequired} are null and it closes with totals and no outcome.
 *
 * <p>The vote is secret from members, the committee and auditors, not from someone with full database access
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
        Integer quorumRequired,
        boolean beforePassRules) {

    public enum Status { OPEN, CLOSED }

    public Resolution {
        options = List.copyOf(options);
        if (beforePassRules != (passRule == null) || beforePassRules != (quorumRequired == null)) {
            throw new IllegalArgumentException(
                    "a resolution has a pass rule and a quorum, unless it was put before pass rules");
        }
    }

    /**
     * The outcome of the frozen rule and quorum for the totals, or null for a resolution put before pass rules:
     * no rule was chosen for it, so nothing says whether its totals passed.
     */
    public PassRule.Outcome outcome(int[] optionWeights, int rollWeight) {
        return beforePassRules ? null : passRule.outcome(optionWeights, rollWeight, quorumRequired);
    }

    public boolean acceptsBallotsAt(Instant now) {
        return status == Status.OPEN && !now.isBefore(opensAt) && now.isBefore(closesAt);
    }
}
