package com.societix.governance.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A non-binding opinion poll (SOC-167). It is never a resolution: it has no ballot, quorum or tally,
 * and {@link #binding()} is always false.
 */
public record Poll(
        UUID id,
        UUID tenantId,
        String question,
        List<String> options,
        Audience audience,
        RespondentUnit oneResponsePer,
        Instant opensAt,
        Instant closesAt,
        ResultsVisibility resultsVisibility,
        Status status,
        UUID createdBy,
        UUID closedBy,
        Instant closedAt,
        String idempotencyKey,
        Instant createdAt,
        long version) {

    /** Who may respond: any approved member, members who own a unit, or members who live in one. */
    public enum Audience {
        MEMBERS, OWNERS, RESIDENTS;

        /** Whether tenants and family can answer, which the app shows as a "Tenants included" label (SOC-161). */
        public boolean includesTenants() {
            return this != OWNERS;
        }
    }

    /** Whether each member answers, or each unit answers once for all its people. */
    public enum RespondentUnit { MEMBER, UNIT }

    /** Results as the poll runs, only once it closes, or only for the committee. */
    public enum ResultsVisibility { LIVE, AFTER_CLOSE, COMMITTEE_ONLY }

    public enum Status { OPEN, CLOSED }

    /** The label every poll carries in the API and the app. */
    public static final String LABEL = "non-binding";

    public boolean binding() {
        return false;
    }

    public boolean acceptsResponsesAt(Instant now) {
        return status == Status.OPEN && !now.isBefore(opensAt) && now.isBefore(closesAt);
    }

    public boolean closedAt(Instant now) {
        return status == Status.CLOSED || !now.isBefore(closesAt);
    }
}
