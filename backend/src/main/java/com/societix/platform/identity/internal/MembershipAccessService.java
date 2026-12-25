package com.societix.platform.identity.internal;

import com.societix.platform.identity.access.CommitteeAccessTransfer;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.access.MembershipAccessException;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link MembershipAccess} over {@code society_membership}.
 *
 * <p>Every method joins the caller's transaction ({@link Propagation#MANDATORY} for the write), so a
 * committee handover revokes and grants access in the same transaction as its own records. The
 * society comes from {@link TenantSql}, which refuses any society other than the verified request
 * society.
 */
@Service
class MembershipAccessService implements MembershipAccess {

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TenantSql tenantSql;
    private final OutboxWriter outboxWriter;

    MembershipAccessService(
            JdbcTemplate jdbcTemplate, JsonMapper jsonMapper, TenantSql tenantSql, OutboxWriter outboxWriter) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.tenantSql = tenantSql;
        this.outboxWriter = outboxWriter;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UUID> approvedMembershipOf(UUID societyId, UUID userId) {
        tenantSql.setTenant(societyId);
        return jdbcTemplate.queryForList(
                        """
                        SELECT id FROM society_membership
                        WHERE tenant_id = ? AND identity_id = ? AND status = 'APPROVED'
                        """,
                        UUID.class,
                        societyId,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> lockApprovedMembershipOf(UUID societyId, UUID userId) {
        tenantSql.setTenant(societyId);
        // The same order as a suspension (MembershipService.setSuspended: the society FOR UPDATE, then the
        // membership), so the two never deadlock. KEY SHARE on the society waits only for a FOR UPDATE.
        jdbcTemplate.queryForList("SELECT id FROM society WHERE id = ? FOR KEY SHARE", UUID.class, societyId);
        // FOR SHARE waits for an uncommitted status change and then re-checks the row as committed.
        return jdbcTemplate.queryForList(
                        """
                        SELECT id FROM society_membership
                        WHERE tenant_id = ? AND identity_id = ? AND status = 'APPROVED'
                        ORDER BY id
                        FOR SHARE
                        """,
                        UUID.class,
                        societyId,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    @Transactional(readOnly = true)
    public void requireApprovedResidents(UUID societyId, Collection<UUID> membershipIds) {
        tenantSql.setTenant(societyId);
        for (UUID membershipId : Set.copyOf(membershipIds)) {
            Integer matches = jdbcTemplate.queryForObject(
                    """
                    SELECT count(*) FROM society_membership
                    WHERE tenant_id = ? AND id = ? AND status = 'APPROVED' AND membership_type = 'RESIDENT'
                    """,
                    Integer.class,
                    societyId,
                    membershipId);
            if (matches == null || matches != 1) {
                throw new MembershipAccessException("Every member must be an approved resident of this society");
            }
        }
    }

    @Override
    @Transactional(readOnly = true)
    public void requireNoAccountants(UUID societyId, Collection<UUID> membershipIds) {
        tenantSql.setTenant(societyId);
        for (UUID membershipId : Set.copyOf(membershipIds)) {
            Integer matches = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM society_membership WHERE tenant_id = ? AND id = ? AND roles @> '[\"ACCOUNTANT\"]'::jsonb",
                    Integer.class,
                    societyId,
                    membershipId);
            if (matches != null && matches > 0) {
                throw new MembershipAccessException("An ACCOUNTANT cannot take a committee seat");
            }
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Set<Role>> currentCommitteeRoles(UUID societyId) {
        tenantSql.setTenant(societyId);
        Map<UUID, Set<Role>> committee = new LinkedHashMap<>();
        for (MembershipRoles membership : membersWithCommitteeRoles(societyId, false)) {
            Set<Role> committeeRoles = committeeRolesOf(membership.roles());
            if (!committeeRoles.isEmpty()) {
                committee.put(membership.id(), committeeRoles);
            }
        }
        return Map.copyOf(committee);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public CommitteeAccessTransfer transferCommitteeAccess(
            UUID societyId, Map<UUID, Set<Role>> incomingCommitteeRoles) {
        tenantSql.setTenant(societyId);
        validateIncoming(incomingCommitteeRoles);
        lockSociety(societyId);
        requireApprovedResidents(societyId, incomingCommitteeRoles.keySet());

        Map<UUID, Set<Role>> before = new LinkedHashMap<>();
        for (MembershipRoles membership : membersWithCommitteeRoles(societyId, true)) {
            before.put(membership.id(), membership.roles());
        }
        for (UUID incoming : incomingCommitteeRoles.keySet()) {
            if (!before.containsKey(incoming)) {
                before.put(incoming, lockedRoles(societyId, incoming));
            }
        }

        List<CommitteeAccessTransfer.RoleChange> changes = new ArrayList<>();
        for (Map.Entry<UUID, Set<Role>> entry : before.entrySet()) {
            Set<Role> after = EnumSet.noneOf(Role.class);
            entry.getValue().stream().filter(role -> !role.isCommitteeRole()).forEach(after::add);
            after.addAll(incomingCommitteeRoles.getOrDefault(entry.getKey(), Set.of()));
            if (Role.combineAccountantWithChecker(after)) {
                // SOC-51: the same rule as approval and role changes; the whole transfer is refused.
                throw new MembershipAccessException(
                        "An ACCOUNTANT cannot take a committee seat; change their roles before the handover");
            }
            if (after.equals(entry.getValue())) {
                continue;
            }
            int updated = jdbcTemplate.update(
                    """
                    UPDATE society_membership
                    SET roles = ?::jsonb, authorization_version = authorization_version + 1
                    WHERE tenant_id = ? AND id = ? AND status IN ('APPROVED', 'SUSPENDED')
                    """,
                    writeRoles(after),
                    societyId,
                    entry.getKey());
            if (updated != 1) {
                throw new MembershipAccessException("A committee member's access could not be changed");
            }
            outboxWriter.append(new OutboxEvent(
                    societyId,
                    MembershipService.CLAIMS_SYNC_EVENT,
                    jsonMapper.createObjectNode().put("membershipId", entry.getKey().toString())));
            changes.add(new CommitteeAccessTransfer.RoleChange(entry.getKey(), entry.getValue(), after));
        }
        return new CommitteeAccessTransfer(changes);
    }

    @Override
    public CommitteeGrant grantCommitteeRole(UUID societyId, UUID membershipId, Role role) {
        tenantSql.setTenant(societyId);
        requireCommitteeRole(role);
        lockSociety(societyId);
        // Checked after the society lock, so a suspension committed before it is seen here.
        if (!isApprovedResident(societyId, membershipId)) {
            return CommitteeGrant.NOT_ELIGIBLE;
        }
        Set<Role> before = lockedRoles(societyId, membershipId);
        if (before.contains(role)) {
            return CommitteeGrant.ALREADY_HELD;
        }
        Set<Role> after = EnumSet.noneOf(Role.class);
        after.addAll(before);
        after.add(role);
        if (Role.combineAccountantWithChecker(after)) {
            // SOC-51: an accountant never also approves or executes money commands, so leave cover
            // can't give one a committee role, even one who became an accountant after it was approved.
            return CommitteeGrant.NOT_ELIGIBLE;
        }
        changeRoles(societyId, membershipId, after);
        return CommitteeGrant.ADDED;
    }

    private boolean isApprovedResident(UUID societyId, UUID membershipId) {
        Integer matches = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM society_membership WHERE tenant_id = ? AND id = ? "
                        + "AND status = 'APPROVED' AND membership_type = 'RESIDENT'",
                Integer.class,
                societyId,
                membershipId);
        return matches != null && matches == 1;
    }

    @Override
    public boolean revokeCommitteeRole(UUID societyId, UUID membershipId, Role role) {
        tenantSql.setTenant(societyId);
        requireCommitteeRole(role);
        lockSociety(societyId);
        Set<Role> before = jdbcTemplate.query(
                        "SELECT roles::text FROM society_membership WHERE tenant_id = ? AND id = ? "
                                + "AND status IN ('APPROVED', 'SUSPENDED') FOR UPDATE",
                        (rs, rowNum) -> readRoles(rs.getString(1)),
                        societyId,
                        membershipId)
                .stream()
                .findFirst()
                .orElse(Set.of());
        if (!before.contains(role)) {
            return false;
        }
        Set<Role> after = EnumSet.noneOf(Role.class);
        before.stream().filter(held -> held != role).forEach(after::add);
        changeRoles(societyId, membershipId, after);
        return true;
    }

    private static void requireCommitteeRole(Role role) {
        if (role == null || !role.isCommitteeRole()) {
            throw new MembershipAccessException("Only a committee role can be delegated");
        }
    }

    /** Writes the roles with a new authorization version and queues the claims sync, as a transfer does. */
    private void changeRoles(UUID societyId, UUID membershipId, Set<Role> roles) {
        int updated = jdbcTemplate.update(
                """
                UPDATE society_membership
                SET roles = ?::jsonb, authorization_version = authorization_version + 1
                WHERE tenant_id = ? AND id = ? AND status IN ('APPROVED', 'SUSPENDED')
                """,
                writeRoles(roles),
                societyId,
                membershipId);
        if (updated != 1) {
            throw new MembershipAccessException("A committee member's access could not be changed");
        }
        outboxWriter.append(new OutboxEvent(
                societyId,
                MembershipService.CLAIMS_SYNC_EVENT,
                jsonMapper.createObjectNode().put("membershipId", membershipId.toString())));
    }

    private static void validateIncoming(Map<UUID, Set<Role>> incoming) {
        if (incoming == null || incoming.isEmpty()) {
            throw new MembershipAccessException("The incoming committee must have members");
        }
        boolean secretary = false;
        for (Set<Role> roles : incoming.values()) {
            if (roles == null || roles.isEmpty() || !Role.COMMITTEE_ROLES.containsAll(roles)) {
                throw new MembershipAccessException("Each incoming member needs one or more committee roles");
            }
            secretary |= roles.contains(Role.SECRETARY);
        }
        if (!secretary) {
            throw new MembershipAccessException("The incoming committee must include a secretary");
        }
    }

    /**
     * Memberships holding a committee role. The transfer also locks and revokes suspended members, so
     * lifting a suspension can never bring back a previous committee's access.
     */
    private List<MembershipRoles> membersWithCommitteeRoles(UUID societyId, boolean forTransfer) {
        return jdbcTemplate.query(
                """
                SELECT id, roles::text AS roles FROM society_membership sm
                WHERE tenant_id = ? AND status IN (?, ?)
                  AND EXISTS (
                      SELECT 1 FROM jsonb_array_elements_text(sm.roles) AS role(name)
                      WHERE role.name IN ('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER'))
                ORDER BY id
                """
                        + (forTransfer ? " FOR UPDATE" : ""),
                (rs, rowNum) -> new MembershipRoles(rs.getObject("id", UUID.class), readRoles(rs.getString("roles"))),
                societyId,
                "APPROVED",
                forTransfer ? "SUSPENDED" : "APPROVED");
    }

    private Set<Role> lockedRoles(UUID societyId, UUID membershipId) {
        return jdbcTemplate.query(
                        """
                        SELECT roles::text FROM society_membership
                        WHERE tenant_id = ? AND id = ? AND status = 'APPROVED'
                        FOR UPDATE
                        """,
                        (rs, rowNum) -> readRoles(rs.getString(1)),
                        societyId,
                        membershipId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new MembershipAccessException(
                        "Every member must be an approved resident of this society"));
    }

    private void lockSociety(UUID societyId) {
        if (jdbcTemplate.queryForList("SELECT id FROM society WHERE id = ? FOR UPDATE", UUID.class, societyId)
                .isEmpty()) {
            throw new MembershipAccessException("Society was not found");
        }
    }

    private static Set<Role> committeeRolesOf(Set<Role> roles) {
        Set<Role> committee = EnumSet.noneOf(Role.class);
        roles.stream().filter(Role::isCommitteeRole).forEach(committee::add);
        return Set.copyOf(committee);
    }

    private Set<Role> readRoles(String json) {
        try {
            JsonNode roles = jsonMapper.readTree(json);
            Set<Role> values = new LinkedHashSet<>();
            roles.forEach(value -> Role.fromClaim(value.asString()).ifPresent(values::add));
            return Set.copyOf(values);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Stored membership roles are invalid", exception);
        }
    }

    private String writeRoles(Set<Role> roles) {
        try {
            return jsonMapper.writeValueAsString(roles.stream().map(Role::name).sorted().toList());
        } catch (JacksonException exception) {
            throw new IllegalStateException("Could not serialize membership roles", exception);
        }
    }

    private record MembershipRoles(UUID id, Set<Role> roles) {}
}
