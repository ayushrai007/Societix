package com.societix.platform.identity.internal;

import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Synchronizes current membership claims; the database row wins over possibly older outbox payloads. */
@Component
public class FirebaseClaimsSyncHandler implements OutboxEventHandler {

    private static final String HANDLER_KEY = "platform.firebase-membership-claims";

    private final JdbcTemplate jdbcTemplate;
    private final FirebaseClaimsClient firebaseClaims;
    private final JsonMapper jsonMapper;

    public FirebaseClaimsSyncHandler(
            JdbcTemplate jdbcTemplate, FirebaseClaimsClient firebaseClaims, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.firebaseClaims = firebaseClaims;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public String eventType() {
        return MembershipService.CLAIMS_SYNC_EVENT;
    }

    @Override
    public String handlerKey() {
        return HANDLER_KEY;
    }

    @Override
    @Transactional
    public void handle(OutboxMessage message) {
        UUID membershipId = UUID.fromString(message.payload().get("membershipId").asString());
        // One person's claims are written one at a time: lock the person first, then the membership, the same
        // order as selecting a society. A sync that reads the selection can then not write its claims after a
        // later switch has written the newer society's claims.
        List<UUID> identity = jdbcTemplate.queryForList(
                "SELECT identity_id FROM society_membership WHERE tenant_id = ? AND id = ?",
                UUID.class,
                message.societyId(),
                membershipId);
        if (identity.isEmpty()) {
            throw new IllegalStateException("Membership for claim synchronization was not found");
        }
        jdbcTemplate.queryForList(
                "SELECT id FROM identity_account WHERE id = ? FOR UPDATE", UUID.class, identity.getFirst());
        List<MembershipClaims> current = jdbcTemplate.query(
                """
                SELECT sm.identity_id, sm.status, sm.roles::text AS roles, sm.authorization_version,
                       ia.firebase_uid, pa.status AS platform_admin_status,
                       pa.authorization_version AS platform_admin_version
                FROM society_membership sm
                JOIN identity_account ia ON ia.id = sm.identity_id
                LEFT JOIN platform_admin_account pa ON pa.identity_id = ia.id
                WHERE sm.tenant_id = ? AND sm.id = ?
                FOR UPDATE OF sm
                """,
                (rs, rowNum) -> new MembershipClaims(
                        rs.getObject("identity_id", UUID.class),
                        MembershipStatus.valueOf(rs.getString("status")),
                        rs.getString("roles"),
                        rs.getLong("authorization_version"),
                        rs.getString("firebase_uid"),
                        rs.getString("platform_admin_status"),
                        rs.getObject("platform_admin_version", Long.class)),
                message.societyId(),
                membershipId);
        if (current.isEmpty()) {
            throw new IllegalStateException("Membership for claim synchronization was not found");
        }

        MembershipClaims membership = current.getFirst();
        boolean approvedMembership = membership.status() == MembershipStatus.APPROVED;
        if (approvedMembership) {
            // A first approval becomes the person's selected society (SOC-15).
            jdbcTemplate.update(
                    "UPDATE identity_account SET selected_society_id = ? WHERE id = ? AND selected_society_id IS NULL",
                    message.societyId(),
                    membership.identityId());
        }
        UUID selected = jdbcTemplate.queryForObject(
                "SELECT selected_society_id FROM identity_account WHERE id = ?", UUID.class, membership.identityId());
        if (selected != null && !selected.equals(message.societyId())) {
            // The token speaks for the selected society only. This membership's claims are not in it, so it
            // stays unsynchronized; they are written when the person selects its society
            // (POST /api/v1/session/society).
            return;
        }
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", membership.identityId().toString());
        List<Role> roles = new ArrayList<>();
        if (approvedMembership) {
            claims.put("tenantId", message.societyId().toString());
            claims.put("membershipAuthorizationVersion", membership.authorizationVersion());
            roles.addAll(readRoles(membership.rolesJson()));
        }
        boolean activePlatformAdmin = "ACTIVE".equals(membership.platformAdminStatus());
        if (activePlatformAdmin) {
            roles.add(Role.PLATFORM_ADMIN);
        }
        claims.put("roles", roles.stream().map(Role::name).toList());
        claims.put(
                "authorizationVersion",
                activePlatformAdmin ? membership.platformAdminVersion() : membership.authorizationVersion());
        firebaseClaims.setCustomClaims(membership.firebaseUid(), Map.copyOf(claims));
        markSynchronized(message.societyId(), membershipId, membership.authorizationVersion());
    }

    private void markSynchronized(UUID societyId, UUID membershipId, long authorizationVersion) {
        jdbcTemplate.update(
                """
                UPDATE society_membership SET claims_sync_version = ?
                WHERE tenant_id = ? AND id = ? AND authorization_version = ?
                """,
                authorizationVersion,
                societyId,
                membershipId,
                authorizationVersion);
    }

    private List<Role> readRoles(String json) {
        try {
            JsonNode rolesNode = jsonMapper.readTree(json);
            List<Role> roles = new ArrayList<>();
            rolesNode.forEach(role -> Role.fromClaim(role.asString()).ifPresent(roles::add));
            return List.copyOf(roles);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Stored membership roles are invalid", exception);
        }
    }

    private record MembershipClaims(
            UUID identityId,
            MembershipStatus status,
            String rolesJson,
            long authorizationVersion,
            String firebaseUid,
            String platformAdminStatus,
            Long platformAdminVersion) {}
}
