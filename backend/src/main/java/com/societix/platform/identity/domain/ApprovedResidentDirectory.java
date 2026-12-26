package com.societix.platform.identity.domain;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Lists a society's approved residents from the SOC-11 membership model, for modules that address
 * every resident (for example statutory meeting notices).
 *
 * <p>A resident is an identity with an {@code APPROVED} {@code RESIDENT} membership in the society.
 * Pending, rejected, and suspended memberships and security guards are excluded. IDs are SOC-11
 * identity IDs (the token {@code userId} claim). The lookup runs inside the caller's transaction and
 * under row-level security; during a society-scoped request {@link TenantSql#setTenant(UUID)} refuses
 * any society other than the verified one.
 */
@Component
@NamedInterface("resident-directory")
public class ApprovedResidentDirectory {

    private final JdbcTemplate jdbcTemplate;
    private final TenantSql tenantSql;

    public ApprovedResidentDirectory(JdbcTemplate jdbcTemplate, TenantSql tenantSql) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSql = tenantSql;
    }

    /** Approved resident identity IDs of {@code societyId}, in a stable order. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> approvedResidentIds(UUID societyId) {
        tenantSql.setTenant(societyId);
        return jdbcTemplate.queryForList(
                """
                SELECT identity_id
                FROM society_membership
                WHERE tenant_id = ?
                  AND membership_type = 'RESIDENT'
                  AND status = 'APPROVED'
                ORDER BY identity_id
                """,
                UUID.class,
                societyId);
    }

    /** Whether {@code identityId} is an approved resident of {@code societyId}. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean isApprovedResident(UUID societyId, UUID identityId) {
        tenantSql.setTenant(societyId);
        Boolean approved = jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM society_membership
                    WHERE tenant_id = ? AND identity_id = ?
                      AND membership_type = 'RESIDENT' AND status = 'APPROVED')
                """,
                Boolean.class,
                societyId,
                identityId);
        return Boolean.TRUE.equals(approved);
    }

    /**
     * Approved resident identity IDs of {@code societyId} whose membership holds any of {@code roles},
     * in a stable order (SOC-166 notice audiences).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> approvedResidentIdsWithAnyRole(UUID societyId, java.util.Collection<Role> roles) {
        tenantSql.setTenant(societyId);
        return jdbcTemplate.queryForList(
                """
                SELECT identity_id
                FROM society_membership
                WHERE tenant_id = ?
                  AND membership_type = 'RESIDENT'
                  AND status = 'APPROVED'
                  AND EXISTS (SELECT 1 FROM jsonb_array_elements_text(roles) AS held(role)
                              WHERE held.role = ANY (string_to_array(?, ',')))
                ORDER BY identity_id
                """,
                UUID.class,
                societyId,
                String.join(",", roles.stream().map(Role::name).sorted().toList()));
    }
}
