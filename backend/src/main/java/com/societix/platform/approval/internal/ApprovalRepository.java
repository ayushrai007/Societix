package com.societix.platform.approval.internal;

import com.societix.platform.approval.ApprovalLevelSpec;
import com.societix.platform.approval.ApprovalPolicyView;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalRoundStatus;
import com.societix.platform.identity.domain.Role;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** SQL for approval policies, rounds and decisions. Every statement runs under the request's tenant (RLS). */
@Repository
public class ApprovalRepository {

    private static final String ROUND_COLUMNS = """
            r.id, r.tenant_id, r.subject_type, r.subject_id, r.subject_digest, r.amount_minor, r.maker_id,
            r.policy_id, p.policy_version, r.status, r.current_level, r.final_level, l.required_approvals,
            (SELECT count(*) FROM approval_decision d WHERE d.tenant_id = r.tenant_id AND d.round_id = r.id
                AND d.level_no = r.current_level AND d.decision = 'APPROVE') AS approvals_at_level,
            l.approver_role, l.approver_user_id, r.version, r.opened_at
            FROM approval_round r
            JOIN approval_policy p ON p.tenant_id = r.tenant_id AND p.id = r.policy_id
            JOIN approval_level l ON l.tenant_id = r.tenant_id AND l.policy_id = r.policy_id
                AND l.level_no = r.current_level
            """;

    private final JdbcTemplate jdbc;

    public ApprovalRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes work on one key for the rest of the transaction; the runtime role cannot always lock rows. */
    public void lock(String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> null, key);
    }

    public Optional<ApprovalPolicyView> currentPolicy(String subjectType) {
        List<UUID> ids = jdbc.queryForList("""
                SELECT id FROM approval_policy WHERE subject_type = ?
                ORDER BY policy_version DESC LIMIT 1
                """, UUID.class, subjectType);
        return ids.stream().findFirst().map(this::policy);
    }

    public ApprovalPolicyView policy(UUID policyId) {
        return jdbc.queryForObject("SELECT id, subject_type, policy_version FROM approval_policy WHERE id = ?",
                (rs, row) -> new ApprovalPolicyView(rs.getObject("id", UUID.class), rs.getString("subject_type"),
                        rs.getInt("policy_version"), levels(policyId)), policyId);
    }

    public List<ApprovalLevelSpec> levels(UUID policyId) {
        return jdbc.query("""
                SELECT threshold_minor, required_approvals, approver_role, approver_user_id FROM approval_level
                WHERE policy_id = ? ORDER BY level_no
                """, (rs, row) -> new ApprovalLevelSpec((Long) rs.getObject("threshold_minor"),
                rs.getInt("required_approvals"), role(rs.getString("approver_role")),
                rs.getObject("approver_user_id", UUID.class)), policyId);
    }

    public int nextPolicyVersion(String subjectType) {
        return jdbc.queryForObject(
                "SELECT coalesce(max(policy_version), 0) + 1 FROM approval_policy WHERE subject_type = ?",
                Integer.class, subjectType);
    }

    public void insertPolicy(UUID tenantId, UUID id, String subjectType, int version, UUID createdBy,
            List<ApprovalLevelSpec> levels) {
        jdbc.update("""
                INSERT INTO approval_policy (tenant_id, id, subject_type, policy_version, created_by)
                VALUES (?, ?, ?, ?, ?)
                """, tenantId, id, subjectType, version, createdBy);
        for (int i = 0; i < levels.size(); i++) {
            jdbc.update("""
                    INSERT INTO approval_level (tenant_id, policy_id, level_no, threshold_minor, required_approvals,
                        approver_role, approver_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, tenantId, id, i + 1, levels.get(i).thresholdMinor(), levels.get(i).requiredApprovals(),
                    levels.get(i).approverRole() == null ? null : levels.get(i).approverRole().name(),
                    levels.get(i).approverUserId());
        }
    }

    public Optional<ApprovalRound> pending(String subjectType, UUID subjectId) {
        return jdbc.query("SELECT " + ROUND_COLUMNS
                        + " WHERE r.subject_type = ? AND r.subject_id = ? AND r.status = 'PENDING'",
                ApprovalRepository::round, subjectType, subjectId).stream().findFirst();
    }

    public Optional<ApprovalRound> round(UUID roundId) {
        return jdbc.query("SELECT " + ROUND_COLUMNS + " WHERE r.id = ?", ApprovalRepository::round, roundId)
                .stream().findFirst();
    }

    public Optional<String[]> subjectOf(UUID roundId) {
        return jdbc.query("SELECT subject_type, subject_id FROM approval_round WHERE id = ?",
                (rs, row) -> new String[] {rs.getString(1), rs.getString(2)}, roundId).stream().findFirst();
    }

    public void insertRound(UUID tenantId, UUID id, String subjectType, UUID subjectId, String digest, Long amountMinor,
            UUID makerId, UUID policyId, int finalLevel, Instant openedAt) {
        jdbc.update("""
                INSERT INTO approval_round (tenant_id, id, subject_type, subject_id, subject_digest, amount_minor,
                    maker_id, policy_id, status, current_level, final_level, version, opened_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', 1, ?, 1, ?)
                """, tenantId, id, subjectType, subjectId, digest, amountMinor, makerId, policyId, finalLevel,
                Timestamp.from(openedAt));
    }

    /** Moves a round on, only from the version it was read at. */
    public boolean advance(UUID roundId, long fromVersion, ApprovalRoundStatus status, int currentLevel, Instant closedAt) {
        return jdbc.update("""
                UPDATE approval_round SET status = ?, current_level = ?, version = version + 1, closed_at = ?
                WHERE id = ? AND version = ? AND status = 'PENDING'
                """, status.name(), currentLevel, closedAt == null ? null : Timestamp.from(closedAt), roundId,
                fromVersion) == 1;
    }

    public boolean decided(UUID roundId, UUID deciderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM approval_decision WHERE round_id = ? AND decider_id = ?)",
                Boolean.class, roundId, deciderId));
    }

    /** Everyone who has recorded a decision in the round, at any level. */
    public Set<UUID> deciders(UUID roundId) {
        return Set.copyOf(jdbc.queryForList("SELECT decider_id FROM approval_decision WHERE round_id = ?", UUID.class,
                roundId));
    }

    public Optional<Long> decisionRoundVersion(UUID roundId, UUID deciderId) {
        return jdbc.queryForList("SELECT round_version FROM approval_decision WHERE round_id = ? AND decider_id = ?",
                Long.class, roundId, deciderId).stream().findFirst();
    }

    public void insertDecision(ApprovalRound round, UUID deciderId, String decision, String reason, Instant at,
            String idempotencyKey) {
        jdbc.update("""
                INSERT INTO approval_decision (tenant_id, id, round_id, round_maker_id, level_no, decider_id, decision,
                    reason, round_version, decided_at, idempotency_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, round.tenantId(), UUID.randomUUID(), round.id(), round.makerId(), round.currentLevel(), deciderId,
                decision, reason, round.version(), Timestamp.from(at), idempotencyKey);
    }

    /** The subject's round on which this person recorded a decision under this Idempotency-Key, if any. */
    public Optional<ApprovalRound> decidedWithKey(String subjectType, UUID subjectId, UUID deciderId,
            String idempotencyKey) {
        return jdbc.query("SELECT " + ROUND_COLUMNS + """
                 WHERE r.subject_type = ? AND r.subject_id = ?
                   AND EXISTS (SELECT 1 FROM approval_decision d WHERE d.tenant_id = r.tenant_id AND d.round_id = r.id
                       AND d.decider_id = ? AND d.idempotency_key = ?)
                 ORDER BY r.opened_at DESC, r.id DESC
                """, ApprovalRepository::round, subjectType, subjectId, deciderId, idempotencyKey)
                .stream().findFirst();
    }

    /** The subject's most recently opened round, whatever its status. */
    public Optional<ApprovalRound> latest(String subjectType, UUID subjectId) {
        return jdbc.query("SELECT " + ROUND_COLUMNS
                        + " WHERE r.subject_type = ? AND r.subject_id = ? ORDER BY r.opened_at DESC, r.id DESC LIMIT 1",
                ApprovalRepository::round, subjectType, subjectId).stream().findFirst();
    }

    /** Whether the person has an approved membership in the society that holds the role. */
    public boolean holdsRole(UUID userId, Role role) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM society_membership
                               WHERE identity_id = ? AND status = 'APPROVED' AND roles @> jsonb_build_array(?::text))
                """, Boolean.class, userId, role.name()));
    }

    /**
     * The society's current committee: everyone with an approved membership holding a committee role, with
     * the committee roles they hold.
     */
    public Map<UUID, Set<Role>> committeeRoles() {
        Map<UUID, Set<Role>> committee = new HashMap<>();
        jdbc.query("""
                SELECT m.identity_id, r.role FROM society_membership m
                CROSS JOIN LATERAL jsonb_array_elements_text(m.roles) AS r(role)
                WHERE m.status = 'APPROVED' AND r.role IN ('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')
                """, (ResultSet rs) -> {
            committee.computeIfAbsent(rs.getObject("identity_id", UUID.class), id -> EnumSet.noneOf(Role.class))
                    .add(Role.valueOf(rs.getString("role")));
        });
        return committee;
    }

    /** Whether the person has an approved membership in the society with at least one committee role. */
    public boolean isCommitteeMember(UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM society_membership
                               WHERE identity_id = ? AND status = 'APPROVED'
                                 AND (roles @> '["SECRETARY"]' OR roles @> '["TREASURER"]'
                                      OR roles @> '["COMMITTEE_MEMBER"]'))
                """, Boolean.class, userId));
    }

    /**
     * Pending rounds the caller may decide on: not their own, not yet decided by them, and with a current
     * level whose role or named person, if it has one, is theirs. Oldest first.
     */
    public List<ApprovalRound> inbox(UUID userId, Instant afterOpenedAt, UUID afterId, int limit) {
        return jdbc.query("SELECT " + ROUND_COLUMNS + """
                 WHERE r.status = 'PENDING' AND r.maker_id <> ?
                   AND NOT EXISTS (SELECT 1 FROM approval_decision d
                                   WHERE d.tenant_id = r.tenant_id AND d.round_id = r.id AND d.decider_id = ?)
                   AND (l.approver_user_id IS NULL OR l.approver_user_id = ?)
                   AND (l.approver_role IS NULL OR EXISTS (
                        SELECT 1 FROM society_membership m
                        WHERE m.tenant_id = r.tenant_id AND m.identity_id = ? AND m.status = 'APPROVED'
                          AND m.roles @> jsonb_build_array(l.approver_role)))
                   AND (?::timestamptz IS NULL OR (r.opened_at, r.id) > (?::timestamptz, ?::uuid))
                 ORDER BY r.opened_at, r.id
                 LIMIT ?
                """, ApprovalRepository::round, userId, userId, userId, userId,
                afterOpenedAt == null ? null : Timestamp.from(afterOpenedAt),
                afterOpenedAt == null ? null : Timestamp.from(afterOpenedAt), afterId, limit);
    }

    private static ApprovalRound round(ResultSet rs, int row) throws SQLException {
        return new ApprovalRound(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("subject_type"),
                rs.getObject("subject_id", UUID.class),
                rs.getString("subject_digest"),
                (Long) rs.getObject("amount_minor"),
                rs.getObject("maker_id", UUID.class),
                rs.getObject("policy_id", UUID.class),
                rs.getInt("policy_version"),
                ApprovalRoundStatus.valueOf(rs.getString("status")),
                rs.getInt("current_level"),
                rs.getInt("final_level"),
                rs.getInt("required_approvals"),
                rs.getInt("approvals_at_level"),
                role(rs.getString("approver_role")),
                rs.getObject("approver_user_id", UUID.class),
                rs.getLong("version"),
                rs.getTimestamp("opened_at").toInstant());
    }

    private static Role role(String name) {
        return name == null ? null : Role.valueOf(name);
    }
}
