package com.societix.platform.approval;

import com.societix.platform.approval.internal.ApprovalRepository;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.web.StaleVersionException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The approval engine (SOC-114). A subject type with no policy gets the default policy on first use:
 * one level that applies to every amount and needs one approval, which is the SOC-106 maker-checker
 * rule. Work on one subject is serialized with a transaction-scoped advisory lock.
 */
@Service
public class ApprovalEngine {

    /** The default for a subject type that has no policy yet: one approval by someone other than the maker. */
    public static final List<ApprovalLevelSpec> DEFAULT_LEVELS = List.of(new ApprovalLevelSpec(null, 1));

    private final TenantSql tenantSql;
    private final ApprovalRepository repository;
    /** Looked up on use: handlers depend on module services that depend on this engine. */
    private final ObjectProvider<ApprovalSubjectHandler> handlers;

    public ApprovalEngine(TenantSql tenantSql, ApprovalRepository repository,
            ObjectProvider<ApprovalSubjectHandler> handlers) {
        this.tenantSql = tenantSql;
        this.repository = repository;
        this.handlers = handlers;
    }

    // ---- policies ------------------------------------------------------------------------------------

    /**
     * Stores a new policy version. Level 1 applies to every amount; each later level needs a threshold
     * no lower than the one before. Rounds already open keep the version they pinned.
     */
    @Transactional
    public ApprovalPolicyView definePolicy(UUID tenantId, UUID actorId, String subjectType, List<ApprovalLevelSpec> levels) {
        tenantSql.setTenant(tenantId);
        String type = subjectType(subjectType);
        validate(levels);
        repository.lock("approval-policy:" + tenantId + ":" + type);
        UUID id = UUID.randomUUID();
        repository.insertPolicy(tenantId, id, type, repository.nextPolicyVersion(type), actorId, levels);
        return repository.policy(id);
    }

    @Transactional
    public ApprovalPolicyView currentPolicy(UUID tenantId, String subjectType) {
        tenantSql.setTenant(tenantId);
        return policyFor(tenantId, subjectType(subjectType));
    }

    private ApprovalPolicyView policyFor(UUID tenantId, String type) {
        Optional<ApprovalPolicyView> current = repository.currentPolicy(type);
        if (current.isPresent()) {
            return current.get();
        }
        repository.lock("approval-policy:" + tenantId + ":" + type);
        return repository.currentPolicy(type).orElseGet(() -> {
            UUID id = UUID.randomUUID();
            repository.insertPolicy(tenantId, id, type, 1, null, DEFAULT_LEVELS);
            return repository.policy(id);
        });
    }

    // ---- rounds --------------------------------------------------------------------------------------

    /**
     * Returns the subject's pending round, opening one under the current policy when there is none.
     * When the pending round was opened for a different subject (another digest, amount or maker), it
     * is superseded and a new round opens: approval starts again.
     */
    @Transactional
    public ApprovalRound open(UUID tenantId, String subjectType, UUID subjectId, String subjectDigest, Long amountMinor,
            UUID makerId) {
        tenantSql.setTenant(tenantId);
        String type = subjectType(subjectType);
        repository.lock(subjectLock(tenantId, type, subjectId));
        Instant now = now();
        Optional<ApprovalRound> pending = repository.pending(type, subjectId);
        if (pending.isPresent()) {
            ApprovalRound round = pending.get();
            if (round.subjectDigest().equals(subjectDigest) && round.makerId().equals(makerId)
                    && java.util.Objects.equals(round.amountMinor(), amountMinor)) {
                return round;
            }
            repository.advance(round.id(), round.version(), ApprovalRoundStatus.SUPERSEDED, round.currentLevel(), now);
        }
        ApprovalPolicyView policy = policyFor(tenantId, type);
        int finalLevel = applicableLevels(policy.levels(), amountMinor);
        UUID id = UUID.randomUUID();
        repository.insertRound(tenantId, id, type, subjectId, subjectDigest, amountMinor, makerId, policy.id(),
                finalLevel, now);
        return repository.round(id).orElseThrow();
    }

    @Transactional(readOnly = true)
    public Optional<ApprovalRound> pending(UUID tenantId, String subjectType, UUID subjectId) {
        tenantSql.setTenant(tenantId);
        return repository.pending(subjectType(subjectType), subjectId);
    }

    @Transactional(readOnly = true)
    public Optional<ApprovalRound> round(UUID tenantId, UUID roundId) {
        tenantSql.setTenant(tenantId);
        return repository.round(roundId);
    }

    /**
     * A decision from the approvals inbox, against the round version the caller saw. A stale version
     * is {@code 409}; so is a decision by the maker or on a round that is no longer pending. A subject
     * type with a handler applies the decision through its owning module.
     */
    @Transactional
    public ApprovalRound decide(UUID tenantId, UUID roundId, UUID deciderId, ApprovalDecisionType decision,
            String reason, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        ApprovalRound seen = repository.round(roundId).orElseThrow(ApprovalEngine::notFound);
        if (seen.version() != expectedVersion) {
            throw new StaleVersionException("approval round", seen.version());
        }
        check(seen, deciderId, decision, reason);
        ApprovalSubjectHandler handler = handlers.orderedStream()
                .filter(candidate -> candidate.subjectType().equals(seen.subjectType())).findFirst().orElse(null);
        if (handler == null) {
            repository.lock(subjectLock(tenantId, seen.subjectType(), seen.subjectId()));
            ApprovalRound round = repository.round(roundId).orElseThrow(ApprovalEngine::notFound);
            if (round.version() != expectedVersion) {
                throw new StaleVersionException("approval round", round.version());
            }
            return record(tenantId, roundId, deciderId, decision, reason);
        }
        // The owning module takes its own locks first (a payout locks its vendor, then itself) and
        // records the decision through record(). The decision must have been made against the version
        // the caller saw; otherwise the whole transaction rolls back as stale.
        handler.decide(tenantId, seen, deciderId, decision, reason);
        Optional<Long> decidedAt = repository.decisionRoundVersion(roundId, deciderId);
        if (decidedAt.isEmpty()) {
            throw new ApprovalConflictException("The approval round no longer takes this decision");
        }
        if (decidedAt.get() != expectedVersion) {
            throw new StaleVersionException("approval round", repository.round(roundId).orElseThrow().version());
        }
        return repository.round(roundId).orElseThrow();
    }

    /**
     * Records one decision on a pending round and moves it on: a rejection closes it; enough approvals
     * at the current level move it to the next applicable level, or approve it at the last one. Used by
     * subject handlers and by the engine itself.
     */
    @Transactional
    public ApprovalRound record(UUID tenantId, UUID roundId, UUID deciderId, ApprovalDecisionType decision,
            String reason) {
        return record(tenantId, roundId, deciderId, decision, reason, null);
    }

    /**
     * As {@link #record(UUID, UUID, UUID, ApprovalDecisionType, String)}, keeping the caller's
     * Idempotency-Key with the decision, so a retry can find the decision it already made
     * ({@link #decidedWithKey}) and replay it instead of deciding again.
     */
    @Transactional
    public ApprovalRound record(UUID tenantId, UUID roundId, UUID deciderId, ApprovalDecisionType decision,
            String reason, String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String[] subject = repository.subjectOf(roundId).orElseThrow(ApprovalEngine::notFound);
        repository.lock(subjectLock(tenantId, subject[0], UUID.fromString(subject[1])));
        ApprovalRound round = repository.round(roundId).orElseThrow(ApprovalEngine::notFound);
        check(round, deciderId, decision, reason);
        Instant now = now();
        repository.insertDecision(round, deciderId, decision.name(), reason == null ? null : reason.trim(), now,
                idempotencyKey);
        boolean moved;
        if (decision == ApprovalDecisionType.REJECT) {
            moved = repository.advance(roundId, round.version(), ApprovalRoundStatus.REJECTED, round.currentLevel(), now);
        } else if (round.approvalsAtLevel() + 1 < round.requiredApprovals()) {
            moved = repository.advance(roundId, round.version(), ApprovalRoundStatus.PENDING, round.currentLevel(), null);
        } else if (round.currentLevel() < round.finalLevel()) {
            moved = repository.advance(roundId, round.version(), ApprovalRoundStatus.PENDING, round.currentLevel() + 1,
                    null);
        } else {
            moved = repository.advance(roundId, round.version(), ApprovalRoundStatus.APPROVED, round.currentLevel(), now);
        }
        if (!moved) {
            throw new ApprovalConflictException("The approval round changed while the decision was recorded");
        }
        return repository.round(roundId).orElseThrow();
    }

    /** The subject's round on which this person recorded a decision under this Idempotency-Key, if any. */
    @Transactional(readOnly = true)
    public Optional<ApprovalRound> decidedWithKey(UUID tenantId, String subjectType, UUID subjectId, UUID deciderId,
            String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        return repository.decidedWithKey(subjectType(subjectType), subjectId, deciderId, idempotencyKey);
    }

    /** The subject's most recently opened round, whatever its status. */
    @Transactional(readOnly = true)
    public Optional<ApprovalRound> latest(UUID tenantId, String subjectType, UUID subjectId) {
        tenantSql.setTenant(tenantId);
        return repository.latest(subjectType(subjectType), subjectId);
    }

    /** Closes the subject's pending round, if any, when the subject ends outside the engine. */
    @Transactional
    public void close(UUID tenantId, String subjectType, UUID subjectId) {
        tenantSql.setTenant(tenantId);
        String type = subjectType(subjectType);
        repository.lock(subjectLock(tenantId, type, subjectId));
        repository.pending(type, subjectId).ifPresent(round ->
                repository.advance(round.id(), round.version(), ApprovalRoundStatus.CLOSED, round.currentLevel(), now()));
    }

    /** Pending rounds across every module that the caller may decide on, oldest first. */
    @Transactional(readOnly = true)
    public List<ApprovalRound> inbox(UUID tenantId, UUID userId, Instant afterOpenedAt, UUID afterId, int limit) {
        tenantSql.setTenant(tenantId);
        return repository.inbox(userId, afterOpenedAt, afterId, limit);
    }

    // ---- rules ---------------------------------------------------------------------------------------

    private static void check(ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason) {
        if (round.status() != ApprovalRoundStatus.PENDING) {
            throw new ApprovalConflictException("The approval round is " + round.status().name().toLowerCase()
                    + " and takes no more decisions");
        }
        if (round.makerId().equals(deciderId)) {
            throw new ApprovalConflictException("The maker cannot decide on their own request");
        }
        if (decision == ApprovalDecisionType.REJECT && (reason == null || reason.isBlank())) {
            throw badRequest("A rejection needs a reason");
        }
        if (reason != null && reason.trim().length() > 500) {
            throw badRequest("The reason must be at most 500 characters");
        }
    }

    /** The number of levels that apply to the amount: level 1 always, later ones above their threshold. */
    static int applicableLevels(List<ApprovalLevelSpec> levels, Long amountMinor) {
        int applicable = 1;
        for (int i = 1; i < levels.size(); i++) {
            Long threshold = levels.get(i).thresholdMinor();
            if (threshold == null || (amountMinor != null && amountMinor > threshold)) {
                applicable = i + 1;
            } else {
                break;
            }
        }
        return applicable;
    }

    private static void validate(List<ApprovalLevelSpec> levels) {
        if (levels == null || levels.isEmpty() || levels.size() > 10) {
            throw badRequest("A policy needs between 1 and 10 levels");
        }
        if (levels.getFirst().thresholdMinor() != null) {
            throw badRequest("Level 1 applies to every amount and takes no threshold");
        }
        long previous = -1;
        for (int i = 0; i < levels.size(); i++) {
            ApprovalLevelSpec level = levels.get(i);
            if (level == null || level.requiredApprovals() < 1 || level.requiredApprovals() > 20) {
                throw badRequest("Each level needs between 1 and 20 approvals");
            }
            if (i > 0) {
                if (level.thresholdMinor() == null || level.thresholdMinor() < 0 || level.thresholdMinor() < previous) {
                    throw badRequest("Levels after the first need thresholds that do not decrease");
                }
                previous = level.thresholdMinor();
            }
        }
    }

    private static String subjectType(String subjectType) {
        if (subjectType == null || !subjectType.matches("^[A-Z][A-Z0-9_]{0,39}$")) {
            throw badRequest("subjectType must be upper-case letters, digits and underscores");
        }
        return subjectType;
    }

    private static String subjectLock(UUID tenantId, String type, UUID subjectId) {
        return "approval:" + tenantId + ":" + type + ":" + subjectId;
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Approval round not found");
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
