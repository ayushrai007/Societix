package com.societix.platform.audit;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Audit metadata for the society bound to the current database transaction. */
public interface AuditLog {

    /** Joins the business transaction. Reusing the same action and opaque operation ID is a no-op. */
    void append(UUID tenantId, Action action, UUID operationId);

    /** Up to {@code limit} entries after chain position {@code after}, in chain order. */
    List<Entry> page(UUID tenantId, long after, int limit);

    /** Export during a trusted session and retain outside the database. */
    Optional<Checkpoint> checkpoint(UUID tenantId);

    Verification verify(UUID tenantId, Checkpoint checkpoint);

    enum Action { LEDGER_POSTED, PAYOUT_REQUESTED, PAYOUT_APPROVED, PAYOUT_SUBMITTED,
        PAYOUT_EXECUTED, VOTE_RECORDED, DATA_DELETED, COMMITTEE_ACCESS_TRANSFERRED, BANK_SIGNATORIES_CHANGED,
        COMMITTEE_DELEGATION_GRANTED, COMMITTEE_DELEGATION_REVOKED }

    record Entry(long position, String action, UUID operationId, OffsetDateTime recordedAt,
                 String previousHash, String entryHash) {}

    record Checkpoint(@NotNull UUID tenantId, @Positive long position,
                      @NotNull @Pattern(regexp = "[0-9a-f]{64}") String hash) {}

    record Verification(boolean valid, boolean checkpointMatches, Long firstInvalidPosition,
                        long entryCount, String headHash) {}
}
