package com.societix.platform.audit;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Audit metadata for the society bound to the current database transaction. */
public interface AuditLog {

    /** Joins the business transaction. Reusing the same action and opaque operation ID is a no-op. */
    void append(UUID tenantId, Action action, UUID operationId);

    /** Append a searchable resource reference in the same transaction as the business change. */
    void append(UUID tenantId, Action action, UUID operationId, String resourceType, UUID resourceId);

    /** Up to {@code limit} entries after chain position {@code after}, in chain order. */
    default List<Entry> page(UUID tenantId, long after, int limit) {
        return page(tenantId, Filter.NONE, after, limit);
    }

    /** As {@link #page(UUID, long, int)}, keeping only entries that match every given filter (SOC-42). */
    List<Entry> page(UUID tenantId, Filter filter, long after, int limit);

    /** Export during a trusted session and retain outside the database. */
    Optional<Checkpoint> checkpoint(UUID tenantId);

    Verification verify(UUID tenantId, Checkpoint checkpoint);

    enum Action { LEDGER_POSTED, PAYOUT_REQUESTED, PAYOUT_APPROVED, PAYOUT_SUBMITTED,
        PAYOUT_EXECUTED, VOTE_RECORDED, DATA_DELETED, COMMITTEE_ACCESS_TRANSFERRED, BANK_SIGNATORIES_CHANGED,
        COMMITTEE_DELEGATION_GRANTED, COMMITTEE_DELEGATION_REVOKED, ACCESS_LOG_CHECKPOINT, SOCIETY_SETTING_CHANGED,
        // SOC-162 (V56): a resolution opened, a refused cast, and a tally pinned by its digest.
        RESOLUTION_OPENED, VOTE_REJECTED, RESOLUTION_TALLIED,
        // SOC-163 (V68): a capex resolution's opening fund balances, pinned by the digest of its lines.
        RESOLUTION_SPENDING_FROZEN }

    /**
     * The record an entry is about and the membership that acted (SOC-42). These are search fields
     * outside the hash chain; {@code actorMembershipId} is null for background work and older entries.
     */
    record Entry(long position, String action, UUID operationId, OffsetDateTime recordedAt,
                 String previousHash, String entryHash, String resourceType, UUID resourceId,
                 UUID actorMembershipId) {}

    /** Optional filters; {@code from} is inclusive and {@code to} exclusive. Null means no filter. */
    record Filter(String resourceType, UUID resourceId, UUID actorMembershipId, Instant from, Instant to) {
        public static final Filter NONE = new Filter(null, null, null, null, null);
    }

    record Checkpoint(@NotNull UUID tenantId, @Positive long position,
                      @NotNull @Pattern(regexp = "[0-9a-f]{64}") String hash) {}

    record Verification(boolean valid, boolean checkpointMatches, Long firstInvalidPosition,
                        long entryCount, String headHash) {}
}
