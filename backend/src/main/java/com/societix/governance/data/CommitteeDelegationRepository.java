package com.societix.governance.data;

import com.societix.governance.domain.CommitteeDelegation;
import com.societix.platform.identity.domain.Role;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Committee leave-cover delegations (SOC-169) of the society bound to the transaction. */
@Repository
public class CommitteeDelegationRepository {

    private static final String SELECT = """
            SELECT id, term_id, delegator_membership_id, delegate_membership_id, role, starts_on, ends_on, reason,
                   recorded_by_membership_id, created_at, applied_at, role_added, lifted_at, revoked_at,
                   revoked_by_membership_id
            FROM committee_delegation
            """;

    private final JdbcTemplate jdbcTemplate;

    public CommitteeDelegationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(UUID tenantId, CommitteeDelegation delegation) {
        jdbcTemplate.update(
                """
                INSERT INTO committee_delegation(
                    id, tenant_id, term_id, delegator_membership_id, delegate_membership_id, role, starts_on,
                    ends_on, reason, recorded_by_membership_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                delegation.id(),
                tenantId,
                delegation.termId(),
                delegation.delegatorMembershipId(),
                delegation.delegateMembershipId(),
                delegation.role().name(),
                delegation.startsOn(),
                delegation.endsOn(),
                delegation.reason(),
                delegation.recordedByMembershipId(),
                Timestamp.from(delegation.createdAt()));
    }

    public Optional<CommitteeDelegation> find(UUID id) {
        return jdbcTemplate.query(SELECT + " WHERE id = ?", this::map, id).stream().findFirst();
    }

    /** Locks the delegation for a change. */
    public Optional<CommitteeDelegation> lock(UUID id) {
        return jdbcTemplate.query(SELECT + " WHERE id = ? FOR UPDATE", this::map, id).stream().findFirst();
    }

    public List<CommitteeDelegation> forTerm(UUID termId, int page, int size) {
        return jdbcTemplate.query(
                SELECT + " WHERE term_id = ? ORDER BY starts_on DESC, created_at DESC, id LIMIT ? OFFSET ?",
                this::map, termId, size + 1, (long) page * size);
    }

    public List<CommitteeDelegation> coveringOn(UUID termId, LocalDate day) {
        return jdbcTemplate.query(
                SELECT + " WHERE term_id = ? AND revoked_at IS NULL AND starts_on <= ? AND ends_on >= ? "
                        + "ORDER BY role, delegator_membership_id, starts_on",
                this::map, termId, day, day);
    }

    /** Delegations whose cover has not been closed yet, locked, oldest first. */
    public List<CommitteeDelegation> open() {
        return jdbcTemplate.query(SELECT + " WHERE lifted_at IS NULL ORDER BY starts_on, id FOR UPDATE", this::map);
    }

    public void markApplied(UUID id, boolean roleAdded) {
        jdbcTemplate.update(
                "UPDATE committee_delegation SET applied_at = now(), role_added = ? WHERE id = ? AND applied_at IS NULL",
                roleAdded, id);
    }

    /** Hands the duty of taking a delegated role away to another running cover of the same role. */
    public void markRoleAdded(UUID id) {
        jdbcTemplate.update("UPDATE committee_delegation SET role_added = true WHERE id = ? AND applied_at IS NOT NULL", id);
    }

    public void markLifted(UUID id) {
        jdbcTemplate.update("UPDATE committee_delegation SET lifted_at = now() WHERE id = ? AND lifted_at IS NULL", id);
    }

    public int revoke(UUID id, UUID revokedBy) {
        return jdbcTemplate.update(
                "UPDATE committee_delegation SET revoked_at = now(), revoked_by_membership_id = ? "
                        + "WHERE id = ? AND revoked_at IS NULL",
                revokedBy, id);
    }

    private CommitteeDelegation map(ResultSet rs, int row) throws SQLException {
        return new CommitteeDelegation(
                rs.getObject("id", UUID.class),
                rs.getObject("term_id", UUID.class),
                rs.getObject("delegator_membership_id", UUID.class),
                rs.getObject("delegate_membership_id", UUID.class),
                Role.valueOf(rs.getString("role")),
                rs.getObject("starts_on", LocalDate.class),
                rs.getObject("ends_on", LocalDate.class),
                rs.getString("reason"),
                rs.getObject("recorded_by_membership_id", UUID.class),
                instant(rs, "created_at"),
                instant(rs, "applied_at"),
                rs.getObject("role_added", Boolean.class),
                instant(rs, "lifted_at"),
                instant(rs, "revoked_at"),
                rs.getObject("revoked_by_membership_id", UUID.class));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
