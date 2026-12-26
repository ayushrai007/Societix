package com.societix.platform.approval;

import com.societix.platform.approval.internal.ApprovalRepository;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.web.StaleVersionException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The approval engine (SOC-114). A subject type with no policy gets its default policy on first use:
 * unless its handler says otherwise, one level that applies to every amount and needs one approval,
 * which is the SOC-106 maker-checker rule. A level may limit who approves at it to one committee role or
 * one person. Work on one subject is serialized with a transaction-scoped advisory lock.
 *
 * <p>A round never opens when no one could complete it, since a round that can only stay pending holds its
 * subject (and, for a sign-off, a period close) for good. Each person decides once per round and the maker
 * never decides, so a policy is refused when it names one person at two levels ({@link #definePolicy},
 * {@code 400}), and a round is refused with {@code 409} when a level that limits who approves names the
 * maker, or when the society's committee, the maker aside, has too few distinct people to fill every
 * level that applies ({@link #openIfRequired}). An open round also keeps a way to completion: an approval
 * after which the people left (the maker and everyone who has decided aside) could no longer fill the
 * remaining levels is refused with {@code 409}, and the round is not in that person's inbox while it would
 * be ({@link #record}, {@link #inbox}); rejections are always allowed. A policy whose levels limit no one
 * opens and decides as before: any committee decider may approve, and the round waits for one.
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
     * Stores a new policy version. Level 1 applies to every amount; a later level applies to every amount
     * too, or above a threshold no lower than the one before. Rounds already open keep the version they
     * pinned.
     */
    @Transactional
    public ApprovalPolicyView definePolicy(UUID tenantId, UUID actorId, String subjectType, List<ApprovalLevelSpec> levels) {
        tenantSql.setTenant(tenantId);
        String type = subjectType(subjectType);
        validate(levels, handler(type));
        for (ApprovalLevelSpec level : levels) {
            if (level.approverUserId() != null && !repository.isCommitteeMember(level.approverUserId())) {
                throw badRequest("approverUserId must be an approved member of the society with a committee role");
            }
        }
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
            ApprovalSubjectHandler handler = handler(type);
            repository.insertPolicy(tenantId, id, type, 1, null, handler == null ? DEFAULT_LEVELS : handler.defaultLevels());
            return repository.policy(id);
        });
    }

    private ApprovalSubjectHandler handler(String type) {
        return handlers.orderedStream().filter(candidate -> candidate.subjectType().equals(type)).findFirst()
                .orElse(null);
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
        return openIfRequired(tenantId, subjectType, subjectId, subjectDigest, amountMinor, makerId)
                .orElseThrow(() -> new IllegalStateException("The " + subjectType + " policy has no levels"));
    }

    /**
     * As {@link #open}, except that when the current policy has no levels, so the maker's own request is
     * enough, no round opens and the answer is empty. A pending round for another subject is still
     * superseded; a pending round for this one stays, under the version it pinned.
     */
    @Transactional
    public Optional<ApprovalRound> openIfRequired(UUID tenantId, String subjectType, UUID subjectId,
            String subjectDigest, Long amountMinor, UUID makerId) {
        tenantSql.setTenant(tenantId);
        String type = subjectType(subjectType);
        repository.lock(subjectLock(tenantId, type, subjectId));
        Instant now = now();
        Optional<ApprovalRound> pending = repository.pending(type, subjectId);
        if (pending.isPresent()) {
            ApprovalRound round = pending.get();
            if (round.subjectDigest().equals(subjectDigest) && round.makerId().equals(makerId)
                    && java.util.Objects.equals(round.amountMinor(), amountMinor)) {
                return Optional.of(round);
            }
            repository.advance(round.id(), round.version(), ApprovalRoundStatus.SUPERSEDED, round.currentLevel(), now);
        }
        ApprovalPolicyView policy = policyFor(tenantId, type);
        if (policy.levels().isEmpty()) {
            return Optional.empty();
        }
        int finalLevel = applicableLevels(policy.levels(), amountMinor);
        // Refused here, in the caller's transaction, so nothing is left pending: a superseded round above
        // rolls back with the refusal.
        checkCompletable(type, policy.levels().subList(0, finalLevel), makerId);
        UUID id = UUID.randomUUID();
        repository.insertRound(tenantId, id, type, subjectId, subjectDigest, amountMinor, makerId, policy.id(),
                finalLevel, now);
        return repository.round(id);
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
        checkEligible(seen, deciderId);
        if (decision == ApprovalDecisionType.APPROVE) {
            checkStillCompletable(seen, deciderId);
        }
        ApprovalSubjectHandler handler = handler(seen.subjectType());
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
     * at the current level move it to the next applicable level, or approve it at the last one. An approval
     * that would leave the round's remaining levels with no one to fill them is refused with {@code 409}
     * ({@link #checkStillCompletable}). Used by subject handlers and by the engine itself.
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
        checkEligible(round, deciderId);
        if (decision == ApprovalDecisionType.APPROVE) {
            checkStillCompletable(round, deciderId);
        }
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

    /**
     * Pending rounds across every module that the caller may decide on, oldest first. A round whose
     * approval by the caller would be refused because it leaves a later level with no one
     * ({@link #checkStillCompletable}) is left out: someone else should approve the current level first.
     */
    @Transactional(readOnly = true)
    public List<ApprovalRound> inbox(UUID tenantId, UUID userId, Instant afterOpenedAt, UUID afterId, int limit) {
        tenantSql.setTenant(tenantId);
        List<ApprovalRound> shown = new ArrayList<>();
        Map<UUID, List<ApprovalLevelSpec>> policies = new HashMap<>();
        Map<UUID, Set<Role>> committee = null;
        Instant cursorAt = afterOpenedAt;
        UUID cursorId = afterId;
        while (shown.size() < limit) {
            List<ApprovalRound> batch = repository.inbox(userId, cursorAt, cursorId, limit);
            for (ApprovalRound round : batch) {
                List<ApprovalLevelSpec> levels = policies.computeIfAbsent(round.policyId(), repository::levels)
                        .subList(0, round.finalLevel());
                if (!limitsNoOne(levels)) {
                    if (committee == null) {
                        committee = repository.committeeRoles();
                    }
                    if (strandsALaterLevel(round, levels, committee, userId) >= 0) {
                        continue;
                    }
                }
                shown.add(round);
                if (shown.size() == limit) {
                    break;
                }
            }
            if (batch.size() < limit) {
                break;
            }
            cursorAt = batch.getLast().openedAt();
            cursorId = batch.getLast().id();
        }
        return shown;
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

    /** At a level limited to one person or one role, only that person or a holder of that role decides. */
    private void checkEligible(ApprovalRound round, UUID deciderId) {
        if (round.approverUserId() != null && !round.approverUserId().equals(deciderId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Level " + round.currentLevel() + " of this approval round is for one named person");
        }
        if (round.approverRole() != null && !repository.holdsRole(deciderId, round.approverRole())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Level " + round.currentLevel() + " of this approval round needs a " + round.approverRole().name());
        }
    }

    /**
     * Refuses a round that no one could complete. Only levels that limit who approves are checked, so a
     * policy that limits no one behaves as before. A level naming the maker can never be decided. Otherwise
     * the applicable levels' approvals need that many distinct deciders, each eligible at the level they
     * fill and none of them the maker, from the society's current committee (each person decides once
     * per round): a matching of approvals to people, found by augmenting paths.
     */
    private void checkCompletable(String type, List<ApprovalLevelSpec> levels, UUID makerId) {
        if (limitsNoOne(levels)) {
            return;
        }
        for (int i = 0; i < levels.size(); i++) {
            if (makerId.equals(levels.get(i).approverUserId())) {
                throw new ApprovalConflictException("Level " + (i + 1) + " of the " + type + " policy names the"
                        + " person making this request, who cannot decide on their own request, so the round could"
                        + " never be completed and is not opened; change the policy, or have someone else ask");
            }
        }
        Map<UUID, Set<Role>> committee = new HashMap<>(repository.committeeRoles());
        committee.remove(makerId);
        int[] needed = levels.stream().mapToInt(ApprovalLevelSpec::requiredApprovals).toArray();
        int level = unfillable(levels, needed, committee);
        if (level >= 0) {
            throw new ApprovalConflictException("Level " + (level + 1) + " of the " + type + " policy cannot be"
                    + " completed: each person decides once per round and the maker never does, and the"
                    + " committee has too few other people who may decide at every level that applies, so the"
                    + " round is not opened; change the policy or the committee, then ask again");
        }
    }

    /**
     * Refuses an approval after which the round could no longer be completed. The people who may still
     * decide are the current committee less the maker and everyone who has already decided in the round;
     * after this approval the decider is one of the latter, and the current level needs one approval
     * fewer. When those people can no longer fill the rest of the current level and every later level that
     * applies, each at a level they may decide, the approval is refused with {@code 409}: it would leave
     * the round pending for good, since someone else must approve here so that the decider can fill the
     * later level. Rejections are never refused. A round already past completion (the committee changed
     * after it opened) loses nothing by an approval, so that is not refused either. Only rounds whose
     * applicable levels limit who approves are checked, so a policy that limits no one decides as before.
     */
    private void checkStillCompletable(ApprovalRound round, UUID deciderId) {
        List<ApprovalLevelSpec> levels = repository.levels(round.policyId()).subList(0, round.finalLevel());
        if (limitsNoOne(levels)) {
            return;
        }
        int level = strandsALaterLevel(round, levels, repository.committeeRoles(), deciderId);
        if (level >= 0) {
            throw new ApprovalConflictException("Approving level " + round.currentLevel() + " now would leave level "
                    + (level + 1) + " of this round with no one left who may approve it: each person decides once per"
                    + " round and the maker never does, so another eligible person must approve level "
                    + round.currentLevel() + " first; a rejection is still allowed");
        }
    }

    /**
     * The 0-based level that the round could no longer fill if {@code deciderId} approved its current
     * level now, or -1 when a way to completion would remain (or none remains even without the approval).
     */
    private int strandsALaterLevel(ApprovalRound round, List<ApprovalLevelSpec> levels,
            Map<UUID, Set<Role>> committee, UUID deciderId) {
        Map<UUID, Set<Role>> people = new HashMap<>(committee);
        people.remove(round.makerId());
        people.keySet().removeAll(repository.deciders(round.id()));
        int current = round.currentLevel() - 1;
        int[] needed = new int[levels.size()];
        needed[current] = Math.max(0, round.requiredApprovals() - round.approvalsAtLevel());
        for (int i = current + 1; i < levels.size(); i++) {
            needed[i] = levels.get(i).requiredApprovals();
        }
        if (unfillable(levels, needed, people) >= 0) {
            return -1;
        }
        people.remove(deciderId);
        needed[current] = Math.max(0, needed[current] - 1);
        return unfillable(levels, needed, people);
    }

    private static boolean limitsNoOne(List<ApprovalLevelSpec> levels) {
        return levels.stream().allMatch(level -> level.approverRole() == null && level.approverUserId() == null);
    }

    /**
     * The first 0-based level whose {@code needed} approvals cannot all be given by distinct people, each
     * eligible at the level they fill, or -1 when every approval can be: a matching of approvals to
     * people, found by augmenting paths.
     */
    private static int unfillable(List<ApprovalLevelSpec> levels, int[] needed, Map<UUID, Set<Role>> committee) {
        List<UUID> people = new ArrayList<>(committee.keySet());
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < levels.size(); i++) {
            for (int n = 0; n < needed[i]; n++) {
                slots.add(i);
            }
        }
        int[] filledBy = new int[people.size()];
        Arrays.fill(filledBy, -1);
        for (int slot = 0; slot < slots.size(); slot++) {
            if (!assign(slot, slots, levels, people, committee, filledBy, new boolean[people.size()])) {
                return slots.get(slot);
            }
        }
        return -1;
    }

    private static boolean assign(int slot, List<Integer> slots, List<ApprovalLevelSpec> levels, List<UUID> people,
            Map<UUID, Set<Role>> committee, int[] filledBy, boolean[] tried) {
        ApprovalLevelSpec level = levels.get(slots.get(slot));
        for (int person = 0; person < people.size(); person++) {
            if (tried[person] || !eligible(level, people.get(person), committee.get(people.get(person)))) {
                continue;
            }
            tried[person] = true;
            if (filledBy[person] < 0 || assign(filledBy[person], slots, levels, people, committee, filledBy, tried)) {
                filledBy[person] = slot;
                return true;
            }
        }
        return false;
    }

    private static boolean eligible(ApprovalLevelSpec level, UUID person, Set<Role> roles) {
        if (level.approverUserId() != null) {
            return level.approverUserId().equals(person);
        }
        return level.approverRole() == null || roles.contains(level.approverRole());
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

    private static void validate(List<ApprovalLevelSpec> levels, ApprovalSubjectHandler handler) {
        boolean emptyAllowed = handler != null && handler.defaultLevels().isEmpty();
        if (levels == null || (levels.isEmpty() && !emptyAllowed) || levels.size() > 10) {
            throw badRequest(emptyAllowed ? "A policy has at most 10 levels" : "A policy needs between 1 and 10 levels");
        }
        boolean hasAmount = handler == null || handler.hasAmount();
        Long previous = null;
        for (int i = 0; i < levels.size(); i++) {
            ApprovalLevelSpec level = levels.get(i);
            if (level == null || level.requiredApprovals() < 1 || level.requiredApprovals() > 20) {
                throw badRequest("Each level needs between 1 and 20 approvals");
            }
            Long threshold = level.thresholdMinor();
            if (threshold != null && !hasAmount) {
                throw badRequest("This subject type has no amount, so its levels take no threshold");
            }
            if (i == 0 && threshold != null) {
                throw badRequest("Level 1 applies to every amount and takes no threshold");
            }
            if (threshold == null && previous != null) {
                throw badRequest("A level without a threshold cannot follow one with a threshold");
            }
            if (threshold != null && (threshold < 0 || (previous != null && threshold < previous))) {
                throw badRequest("Levels after the first need thresholds that do not decrease");
            }
            if (threshold != null) {
                previous = threshold;
            }
            if (level.approverRole() != null && level.approverUserId() != null) {
                throw badRequest("A level names an approverRole or an approverUserId, not both");
            }
            if (level.approverRole() != null && !Role.COMMITTEE_ROLES.contains(level.approverRole())) {
                throw badRequest("approverRole must be SECRETARY, TREASURER or COMMITTEE_MEMBER");
            }
            if (level.approverUserId() != null && level.requiredApprovals() != 1) {
                throw badRequest("A level for one named person needs exactly one approval");
            }
            // Each person decides once per round, so the later of two levels naming them could never finish.
            for (int j = 0; j < i; j++) {
                if (level.approverUserId() != null && level.approverUserId().equals(levels.get(j).approverUserId())) {
                    throw badRequest("Levels " + (j + 1) + " and " + (i + 1) + " name the same approverUserId; each"
                            + " person decides once per round, so level " + (i + 1) + " could never be completed");
                }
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
