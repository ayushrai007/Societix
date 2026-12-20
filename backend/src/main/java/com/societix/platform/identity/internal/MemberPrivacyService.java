package com.societix.platform.identity.internal;

import com.societix.platform.accesslog.AccessLog;
import com.societix.platform.identity.api.DirectoryEntryResponse;
import com.societix.platform.identity.api.PhoneRevealResponse;
import com.societix.platform.identity.api.PrivacyChoicesResponse;
import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Residents' privacy choices, the resident directory that applies them, and the Secretary's logged
 * phone reveal (SOC-142, RES-07). Choices change only what other members see: notifications and the
 * gate still reach the resident on their verified number.
 */
@Service
public class MemberPrivacyService {

    static final String DIRECTORY_PHONE = "DIRECTORY_PHONE";
    static final String HIDDEN = "HIDDEN";

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final PhoneNumberProtector phones;
    private final AccessLog accessLog;
    private final MembershipService memberships;

    public MemberPrivacyService(
            JdbcTemplate jdbc, TenantSql tenantSql, PhoneNumberProtector phones, AccessLog accessLog,
            MembershipService memberships) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.phones = phones;
        this.accessLog = accessLog;
        this.memberships = memberships;
    }

    @Transactional(readOnly = true)
    public PrivacyChoicesResponse myChoices(UUID societyId, UUID identityId) {
        return choices(societyId, ownMembership(societyId, identityId));
    }

    /** Records the choice when it differs from the one in force; the same choice again changes nothing. */
    @Transactional
    public PrivacyChoicesResponse setDirectoryPhone(UUID societyId, UUID identityId, String value) {
        UUID membership = ownMembership(societyId, identityId);
        jdbc.queryForList("SELECT id FROM society_membership WHERE tenant_id = ? AND id = ? FOR UPDATE",
                UUID.class, societyId, membership);
        if (!value.equals(current(societyId, membership))) {
            jdbc.update("""
                    INSERT INTO member_consent_event (tenant_id, membership_id, choice, value, recorded_by_identity_id)
                    VALUES (?, ?, ?, ?, ?)
                    """, societyId, membership, DIRECTORY_PHONE, value, identityId);
        }
        return choices(societyId, membership);
    }

    /**
     * Approved residents of the society with their units and roles. A phone number appears only for a
     * resident who chose to show it to members. Each read is recorded in the access log.
     */
    @Transactional
    public CursorPage<DirectoryEntryResponse> directory(UUID societyId, UUID identityId, String text, String cursorKey, int limit) {
        tenantSql.setTenant(societyId);
        Integer callerIsResident = jdbc.queryForObject("""
                SELECT count(*) FROM society_membership
                WHERE tenant_id = ? AND identity_id = ? AND status = 'APPROVED' AND membership_type = 'RESIDENT'
                """, Integer.class, societyId, identityId);
        if (callerIsResident == 0) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The directory is for residents");
        }
        accessLog.record(societyId, identityId, AccessLog.Kind.DIRECTORY_SEARCH, null, null, "Resident directory");
        List<Object> arguments = new ArrayList<>(List.of(societyId));
        StringBuilder where = new StringBuilder();
        if (text != null && !text.isBlank()) {
            where.append("""
                     AND EXISTS (SELECT 1 FROM unit_occupancy uo
                                 JOIN society_unit su ON su.tenant_id = uo.tenant_id AND su.id = uo.unit_id
                                 WHERE uo.tenant_id = sm.tenant_id AND uo.membership_id = sm.id AND uo.ended_at IS NULL
                                   AND su.unit_label ILIKE ? ESCAPE '\\')""");
            arguments.add("%" + text.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (cursorKey != null) {
            int separator = cursorKey.indexOf('|');
            if (separator < 0) {
                throw Cursors.invalidCursor();
            }
            try {
                arguments.add(Timestamp.from(Instant.parse(cursorKey.substring(0, separator))));
                arguments.add(UUID.fromString(cursorKey.substring(separator + 1)));
            } catch (DateTimeParseException | IllegalArgumentException exception) {
                throw Cursors.invalidCursor();
            }
            where.append(" AND (sm.requested_at, sm.id) > (?, ?)");
        }
        arguments.add(limit + 1);
        List<Map.Entry<String, DirectoryEntryResponse>> rows = jdbc.query("""
                SELECT sm.id, sm.requested_at, sm.roles::text AS roles, ia.phone_number_cipher,
                       COALESCE((SELECT c.value FROM member_consent_event c
                                 WHERE c.tenant_id = sm.tenant_id AND c.membership_id = sm.id AND c.choice = 'DIRECTORY_PHONE'
                                 ORDER BY c.id DESC LIMIT 1), 'HIDDEN') AS directory_phone,
                       COALESCE((SELECT array_agg(su.unit_label ORDER BY su.unit_label)
                                 FROM unit_occupancy uo
                                 JOIN society_unit su ON su.tenant_id = uo.tenant_id AND su.id = uo.unit_id
                                 WHERE uo.tenant_id = sm.tenant_id AND uo.membership_id = sm.id
                                   AND uo.ended_at IS NULL), ARRAY[]::varchar[]) AS unit_labels
                FROM society_membership sm
                JOIN identity_account ia ON ia.id = sm.identity_id
                WHERE sm.tenant_id = ? AND sm.status = 'APPROVED' AND sm.membership_type = 'RESIDENT'
                """ + where + """

                ORDER BY sm.requested_at, sm.id
                LIMIT ?
                """, (rs, rowNum) -> Map.entry(
                        rs.getTimestamp("requested_at").toInstant() + "|" + rs.getObject("id", UUID.class),
                        new DirectoryEntryResponse(
                                rs.getObject("id", UUID.class),
                                List.of((String[]) rs.getArray("unit_labels").getArray()),
                                memberships.readRoles(rs.getString("roles")),
                                "MEMBERS".equals(rs.getString("directory_phone"))
                                        ? phones.decrypt(rs.getBytes("phone_number_cipher"))
                                        : null)),
                arguments.toArray());
        return CursorPage.of(rows, limit, Map.Entry::getKey).map(Map.Entry::getValue);
    }

    /** The full number of a member of the society, for a stated purpose that goes into the access log. */
    @Transactional
    public PhoneRevealResponse revealPhone(UUID societyId, UUID actorIdentityId, UUID membershipId, String purpose) {
        tenantSql.setTenant(societyId);
        List<byte[]> cipher = jdbc.query("""
                SELECT ia.phone_number_cipher FROM society_membership sm
                JOIN identity_account ia ON ia.id = sm.identity_id
                WHERE sm.tenant_id = ? AND sm.id = ? AND sm.status IN ('APPROVED', 'SUSPENDED')
                """, (rs, rowNum) -> rs.getBytes("phone_number_cipher"), societyId, membershipId);
        if (cipher.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Membership was not found");
        }
        accessLog.record(societyId, actorIdentityId, AccessLog.Kind.PHONE_REVEAL, "society_membership", membershipId, purpose);
        return new PhoneRevealResponse(membershipId, phones.decrypt(cipher.getFirst()));
    }

    private UUID ownMembership(UUID societyId, UUID identityId) {
        tenantSql.setTenant(societyId);
        List<UUID> found = jdbc.queryForList("""
                SELECT id FROM society_membership
                WHERE tenant_id = ? AND identity_id = ? AND status IN ('APPROVED', 'SUSPENDED')
                """, UUID.class, societyId, identityId);
        if (found.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No membership in this society");
        }
        return found.getFirst();
    }

    private String current(UUID societyId, UUID membership) {
        List<String> values = jdbc.queryForList("""
                SELECT value FROM member_consent_event
                WHERE tenant_id = ? AND membership_id = ? AND choice = ? ORDER BY id DESC LIMIT 1
                """, String.class, societyId, membership, DIRECTORY_PHONE);
        return values.isEmpty() ? HIDDEN : values.getFirst();
    }

    private PrivacyChoicesResponse choices(UUID societyId, UUID membership) {
        List<PrivacyChoicesResponse.Change> history = jdbc.query("""
                SELECT choice, value, recorded_at FROM member_consent_event
                WHERE tenant_id = ? AND membership_id = ? ORDER BY id DESC
                """, (rs, rowNum) -> new PrivacyChoicesResponse.Change(
                        rs.getString("choice"), rs.getString("value"), rs.getObject("recorded_at", OffsetDateTime.class)),
                societyId, membership);
        return new PrivacyChoicesResponse(current(societyId, membership), history);
    }
}
