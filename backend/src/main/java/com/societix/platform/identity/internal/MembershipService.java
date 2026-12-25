package com.societix.platform.identity.internal;

import com.societix.platform.identity.api.MembershipResponse;
import com.societix.platform.identity.api.MyMembershipResponse;
import com.societix.platform.identity.api.SelectedSocietyResponse;
import com.societix.platform.identity.api.ManagedMembershipResponse;
import com.societix.platform.identity.api.MemberListFilter;
import com.societix.platform.identity.api.OnboardingStatusResponse;
import com.societix.platform.identity.api.PendingMembershipResponse;
import com.societix.platform.identity.api.UnitApplicationDetailsResponse;
import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.data.UnitApplicationRepository;
import com.societix.platform.identity.domain.UnitApplicationDetails;
import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.domain.UnitRelationship;
import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.PhoneMask;
import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.identity.domain.ResidenceRelationship;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class MembershipService {

    static final String CLAIMS_SYNC_EVENT = "platform.membership.claims.sync";
    /** The placeholder V26 gave memberships requested before names were collected. */
    static final String NAME_NOT_GIVEN = "Name not given";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final PhoneNumberProtector phoneNumberProtector;
    private final TenantSql tenantSql;
    private final OutboxWriter outboxWriter;
    private final FirebaseClaimsClient firebaseClaimsClient;
    private final UnitApplicationRepository unitApplications;

    public MembershipService(
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PhoneNumberProtector phoneNumberProtector,
            TenantSql tenantSql,
            OutboxWriter outboxWriter,
            FirebaseClaimsClient firebaseClaimsClient,
            UnitApplicationRepository unitApplications) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.phoneNumberProtector = phoneNumberProtector;
        this.tenantSql = tenantSql;
        this.outboxWriter = outboxWriter;
        this.firebaseClaimsClient = firebaseClaimsClient;
        this.unitApplications = unitApplications;
    }

    @Transactional
    public MembershipResponse requestMembership(
            String firebaseUid,
            String verifiedPhoneNumber,
            UUID societyId,
            MembershipType membershipType,
            UnitApplicationRequest unitApplication,
            String displayName,
            String email) {
        requirePhoneProtectionConfigured();
        validateUnitApplication(membershipType, unitApplication);
        String name = displayName == null ? "" : displayName.strip();
        if (name.isEmpty() || name.length() > 120) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A display name of at most 120 characters is required");
        }
        byte[] encryptedEmail = email == null || email.isBlank() ? null : phoneNumberProtector.encryptEmail(email.strip());
        byte[] encryptedPhone = phoneNumberProtector.encrypt(verifiedPhoneNumber);
        tenantSql.setTenant(societyId);
        if (jdbcTemplate.queryForObject("SELECT count(*) FROM society WHERE id = ?", Integer.class, societyId) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Society was not found");
        }
        if (unitApplication != null && unitApplication.proposedUnit() != null) {
            requireProposedBlock(societyId, unitApplication.proposedUnit());
        }
        if (unitApplication != null && unitApplication.unitId() != null) {
            UnitLifecycleState state = unitApplications.selectableUnitState(societyId, unitApplication.unitId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
            if (state == UnitLifecycleState.INACTIVE) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Inactive units cannot receive membership requests");
            }
        }

        UUID identityId = jdbcTemplate.queryForObject(
                """
                INSERT INTO identity_account (id, firebase_uid, phone_number_cipher)
                VALUES (?, ?, ?)
                ON CONFLICT (firebase_uid) DO UPDATE SET phone_number_cipher = EXCLUDED.phone_number_cipher
                RETURNING id
                """,
                UUID.class,
                UUID.randomUUID(),
                firebaseUid,
                encryptedPhone);
        UUID membershipId = UUID.randomUUID();
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO society_membership (id, tenant_id, identity_id, membership_type, display_name, email_cipher)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    membershipId,
                    societyId,
                    identityId,
                    membershipType.name(),
                    name,
                    encryptedEmail);
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "A membership request for this account is already active in this society", exception);
        }
        if (unitApplication != null) {
            unitApplications.createApplication(societyId, membershipId, unitApplication);
        }
        return getMembership(societyId, membershipId);
    }

    @Transactional(readOnly = true)
    public OnboardingStatusResponse onboardingStatus(
            String firebaseUid, UUID societyId, Long tokenAuthorizationVersion, String tokenTenantId) {
        // A token for another society never speaks for this one, even at the same authorization version.
        boolean tokenForThisSociety = societyId.toString().equals(tokenTenantId);
        tenantSql.setTenant(societyId);
        List<OnboardingStatusResponse> results = jdbcTemplate.query(
                """
                SELECT sm.id, sm.status, sm.authorization_version, sm.claims_sync_version
                FROM society_membership sm
                JOIN identity_account ia ON ia.id = sm.identity_id
                WHERE sm.tenant_id = ? AND ia.firebase_uid = ?
                """,
                (rs, rowNum) -> {
                    MembershipStatus status = MembershipStatus.valueOf(rs.getString("status"));
                    long authorizationVersion = rs.getLong("authorization_version");
                    boolean claimsSyncPending = rs.getLong("claims_sync_version") < authorizationVersion;
                    boolean refreshRequired = (status == MembershipStatus.APPROVED || status == MembershipStatus.SUSPENDED)
                            && (tokenAuthorizationVersion == null
                                    || !tokenForThisSociety
                                    || tokenAuthorizationVersion.longValue() != authorizationVersion);
                    return new OnboardingStatusResponse(
                            societyId,
                            rs.getObject("id", UUID.class),
                            status,
                            claimsSyncPending,
                            refreshRequired,
                            authorizationVersion);
                },
                societyId,
                firebaseUid);
        if (results.isEmpty()) {
            return new OnboardingStatusResponse(societyId, null, null, false, false, null);
        }
        return results.getFirst();
    }

    /** Pending requests in request order, {@code limit} at a time after {@code cursorKey} (SOC-50). */
    @Transactional(readOnly = true)
    public CursorPage<PendingMembershipResponse> pendingMemberships(UUID societyId, String cursorKey, int limit) {
        requirePhoneProtectionConfigured();
        tenantSql.setTenant(societyId);
        return pending(societyId, "", cursorKey, limit);
    }

    /** Approved and suspended members by type, then request order, {@code limit} at a time (SOC-50). */
    @Transactional(readOnly = true)
    public CursorPage<ManagedMembershipResponse> approvedMemberships(UUID societyId, String cursorKey, int limit) {
        return approvedMemberships(societyId, new MemberListFilter(null, null, null, null), cursorKey, limit);
    }

    /**
     * The Secretary's member list (SOC-142): approved and suspended members with a masked phone and their
     * current unit labels, filtered by status, role, unit and unit-label text, in keyset pages.
     */
    @Transactional(readOnly = true)
    public CursorPage<ManagedMembershipResponse> approvedMemberships(
            UUID societyId, MemberListFilter filter, String cursorKey, int limit) {
        requirePhoneProtectionConfigured();
        tenantSql.setTenant(societyId);
        String[] after = cursorParts(cursorKey, 3);
        List<Object> arguments = new java.util.ArrayList<>(List.of(societyId));
        StringBuilder where = new StringBuilder();
        if (filter.status() != null) {
            if (filter.status() != MembershipStatus.APPROVED && filter.status() != MembershipStatus.SUSPENDED) {
                return new CursorPage<>(List.of(), null);
            }
            where.append(" AND sm.status = ?");
            arguments.add(filter.status().name());
        }
        if (filter.role() != null) {
            where.append(" AND sm.roles @> jsonb_build_array(?::text)");
            arguments.add(filter.role().name());
        }
        if (filter.unitId() != null) {
            where.append(MemberUnits.HAS_UNIT);
            arguments.add(filter.unitId());
        }
        if (filter.text() != null && !filter.text().isBlank()) {
            where.append(MemberUnits.HAS_LABEL_LIKE);
            arguments.add("%" + filter.text().strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (after != null) {
            where.append(" AND (sm.membership_type, sm.requested_at, sm.id) > (?, ?, ?)");
            arguments.add(after[0]);
            arguments.add(java.sql.Timestamp.from(instant(after[1])));
            arguments.add(uuid(after[2]));
        }
        arguments.add(limit + 1);
        List<java.util.Map.Entry<String, ManagedMembershipResponse>> rows = jdbcTemplate.query(
                """
                SELECT sm.id, sm.membership_type, sm.status, sm.roles::text AS roles,
                       sm.authorization_version, ia.phone_number_cipher, sm.requested_at,
                       sm.display_name, sm.name_verified_at IS NOT NULL AS name_verified,
                       """ + MemberUnits.LABELS_COLUMN + """

                FROM society_membership sm
                JOIN identity_account ia ON ia.id = sm.identity_id
                WHERE sm.tenant_id = ? AND sm.status IN ('APPROVED', 'SUSPENDED')
                """ + where + """

                ORDER BY sm.membership_type, sm.requested_at, sm.id
                LIMIT ?
                """,
                (rs, rowNum) -> java.util.Map.entry(
                        rs.getString("membership_type") + "|" + rs.getTimestamp("requested_at").toInstant()
                                + "|" + rs.getObject("id", UUID.class),
                        new ManagedMembershipResponse(
                                rs.getObject("id", UUID.class),
                                MembershipType.valueOf(rs.getString("membership_type")),
                                MembershipStatus.valueOf(rs.getString("status")),
                                rs.getString("display_name"),
                                rs.getBoolean("name_verified"),
                                PhoneMask.mask(phoneNumberProtector.decrypt(rs.getBytes("phone_number_cipher"))),
                                readRoles(rs.getString("roles")),
                                rs.getLong("authorization_version"),
                                List.of((String[]) rs.getArray("unit_labels").getArray()))),
                arguments.toArray());
        return CursorPage.of(rows, limit, java.util.Map.Entry::getKey).map(java.util.Map.Entry::getValue);
    }

    @Transactional(readOnly = true)
    public CursorPage<PendingMembershipResponse> firstSecretaryCandidates(UUID societyId, String cursorKey, int limit) {
        requirePhoneProtectionConfigured();
        tenantSql.setOperatorTenant(societyId);
        if (jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM society WHERE id = ? AND initial_secretary_assigned_at IS NULL",
                        Integer.class,
                        societyId)
                == 0) {
            return new CursorPage<>(List.of(), null);
        }
        return pending(societyId, " AND sm.membership_type = 'RESIDENT'", cursorKey, limit);
    }

    private CursorPage<PendingMembershipResponse> pending(
            UUID societyId, String typeClause, String cursorKey, int limit) {
        var applicationDetails = unitApplications.findPendingDetails(societyId);
        String[] after = cursorParts(cursorKey, 2);
        List<Object> arguments = new java.util.ArrayList<>(List.of(societyId));
        String afterClause = "";
        if (after != null) {
            afterClause = " AND (sm.requested_at, sm.id) > (?, ?)";
            arguments.add(java.sql.Timestamp.from(instant(after[0])));
            arguments.add(uuid(after[1]));
        }
        arguments.add(limit + 1);
        List<PendingMembershipResponse> rows = jdbcTemplate.query(
                """
                SELECT sm.id, sm.membership_type, sm.display_name, ia.phone_number_cipher, sm.requested_at,
                       sm.authorization_version
                FROM society_membership sm
                JOIN identity_account ia ON ia.id = sm.identity_id
                WHERE sm.tenant_id = ? AND sm.status = 'PENDING'
                """ + typeClause + afterClause + """

                ORDER BY sm.requested_at, sm.id
                LIMIT ?
                """,
                (rs, rowNum) -> pendingMembershipResponse(rs, applicationDetails),
                arguments.toArray());
        return CursorPage.of(rows, limit, row -> row.requestedAt() + "|" + row.membershipId());
    }

    private static String[] cursorParts(String cursorKey, int parts) {
        if (cursorKey == null) {
            return null;
        }
        String[] split = cursorKey.split("\\|", -1);
        if (split.length != parts) {
            throw Cursors.invalidCursor();
        }
        return split;
    }

    private static java.time.Instant instant(String value) {
        try {
            return java.time.Instant.parse(value);
        } catch (java.time.format.DateTimeParseException exception) {
            throw Cursors.invalidCursor();
        }
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw Cursors.invalidCursor();
        }
    }

    @Transactional
    public MembershipResponse appointFirstSecretary(UUID societyId, UUID membershipId, String platformAdminUid) {
        requireFirebaseClaimsSyncConfigured();
        tenantSql.setOperatorTenant(societyId);
        MembershipType type = requirePendingMembership(societyId, membershipId);
        if (type != MembershipType.RESIDENT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The first secretary must be a resident applicant");
        }
        String candidateUid = jdbcTemplate.queryForObject(
                """
                SELECT ia.firebase_uid FROM society_membership sm
                JOIN identity_account ia ON ia.id = sm.identity_id
                WHERE sm.tenant_id = ? AND sm.id = ? AND sm.status = 'PENDING'
                """,
                String.class,
                societyId,
                membershipId);
        if (platformAdminUid.equals(candidateUid)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Platform administrators cannot appoint themselves");
        }
        int assigned = jdbcTemplate.update(
                "UPDATE society SET initial_secretary_assigned_at = now() WHERE id = ? AND initial_secretary_assigned_at IS NULL",
                societyId);
        if (assigned != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The initial society secretary is already appointed");
        }
        approve(societyId, membershipId, Set.of(Role.SECRETARY), platformAdminUid);
        return getMembership(societyId, membershipId);
    }

    @Transactional
    public MembershipResponse approve(
            UUID societyId, UUID membershipId, Set<Role> roles, String approverFirebaseUid) {
        return approve(societyId, membershipId, roles, approverFirebaseUid, null);
    }

    @Transactional
    public MembershipResponse approve(
            UUID societyId, UUID membershipId, Set<Role> roles, String approverFirebaseUid, UUID selectedUnitId) {
        requireFirebaseClaimsSyncConfigured();
        tenantSql.setTenant(societyId);
        MembershipType membershipType = requirePendingMembership(societyId, membershipId);
        Set<Role> assignedRoles = validateRoles(membershipType, roles);
        if (membershipType == MembershipType.RESIDENT) {
            approveUnitApplication(societyId, membershipId, selectedUnitId);
        } else if (selectedUnitId != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only a resident approval can select a unit");
        }
        return markApproved(societyId, membershipId, assignedRoles, approverFirebaseUid);
    }

    /**
     * Approves a pending resident membership that asked to join {@code unitId}'s household as
     * {@code FAMILY} or {@code CARETAKER}, and records the stay from {@code movedInOn} (SOC-17). This is
     * the Secretary's {@code POST /units/{id}/household-members} for a person who is not a member yet;
     * the request must match the membership's own application.
     */
    @Transactional
    public MembershipResponse approveHouseholdMember(
            UUID societyId,
            UUID membershipId,
            UUID unitId,
            ResidenceRelationship relationship,
            Set<Role> roles,
            String approverFirebaseUid,
            java.time.LocalDate movedInOn) {
        requireFirebaseClaimsSyncConfigured();
        tenantSql.setTenant(societyId);
        MembershipType membershipType = requirePendingMembership(societyId, membershipId);
        if (membershipType != MembershipType.RESIDENT) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pending resident membership was not found");
        }
        Set<Role> assignedRoles = validateRoles(membershipType, roles);
        UnitApplicationDetails application = unitApplications.findForApproval(societyId, membershipId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Resident request has no unit application"));
        if (!unitId.equals(application.unitId()) || application.relationship().residence() != relationship) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The membership request asked for a different unit or relationship");
        }
        UnitLifecycleState state = unitApplications.lockUnitState(societyId, unitId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
        if (state == UnitLifecycleState.INACTIVE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Inactive units cannot receive occupancy");
        }
        if (state == UnitLifecycleState.VACANT) {
            unitApplications.activateVacantUnit(societyId, unitId);
        }
        try {
            unitApplications.createOccupancy(societyId, unitId, membershipId, relationship, movedInOn);
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The member already lives in this unit", exception);
        }
        return markApproved(societyId, membershipId, assignedRoles, approverFirebaseUid);
    }

    private MembershipResponse markApproved(
            UUID societyId, UUID membershipId, Set<Role> assignedRoles, String approverFirebaseUid) {
        String roleJson = writeJson(assignedRoles);
        List<ChangedMembership> changed = jdbcTemplate.query(
                """
                UPDATE society_membership
                SET status = 'APPROVED', roles = ?::jsonb, authorization_version = authorization_version + 1,
                    decided_at = now(), decided_by_firebase_uid = ?,
                    -- Approving means the Secretary saw the name. A placeholder from before SOC-16 stays unverified.
                    name_verified_at = CASE WHEN display_name <> ? THEN now() END,
                    name_verified_by_firebase_uid = CASE WHEN display_name <> ? THEN ? END
                WHERE id = ? AND tenant_id = ? AND status = 'PENDING'
                RETURNING identity_id, authorization_version
                """,
                (rs, rowNum) -> new ChangedMembership(rs.getObject("identity_id", UUID.class), rs.getLong("authorization_version")),
                roleJson,
                approverFirebaseUid,
                NAME_NOT_GIVEN,
                NAME_NOT_GIVEN,
                approverFirebaseUid,
                membershipId,
                societyId);
        if (changed.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Membership request is no longer pending");
        }
        appendClaimsSync(societyId, membershipId);
        return getMembership(societyId, membershipId);
    }

    @Transactional
    public MembershipResponse reject(UUID societyId, UUID membershipId, String approverFirebaseUid) {
        tenantSql.setTenant(societyId);
        int updated = jdbcTemplate.update(
                """
                UPDATE society_membership
                SET status = 'REJECTED', roles = '[]'::jsonb, decided_at = now(), decided_by_firebase_uid = ?
                WHERE id = ? AND tenant_id = ? AND status = 'PENDING'
                """,
                approverFirebaseUid,
                membershipId,
                societyId);
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Membership request is no longer pending");
        }
        return getMembership(societyId, membershipId);
    }

    @Transactional
    public MembershipResponse assignRoles(UUID societyId, UUID membershipId, Set<Role> roles) {
        requireFirebaseClaimsSyncConfigured();
        tenantSql.setTenant(societyId);
        lockSociety(societyId);
        MembershipType membershipType = jdbcTemplate.query(
                        "SELECT membership_type FROM society_membership WHERE id = ? AND tenant_id = ? AND status = 'APPROVED'",
                        (rs, rowNum) -> MembershipType.valueOf(rs.getString(1)),
                        membershipId,
                        societyId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Approved member was not found"));
        Set<Role> assignedRoles = validateRoles(membershipType, roles);
        preserveSecretary(societyId, membershipId, assignedRoles.contains(Role.SECRETARY));
        int updated = jdbcTemplate.update(
                """
                UPDATE society_membership
                SET roles = ?::jsonb, authorization_version = authorization_version + 1
                WHERE id = ? AND tenant_id = ? AND status = 'APPROVED'
                """,
                writeJson(assignedRoles),
                membershipId,
                societyId);
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Member roles could not be updated");
        }
        appendClaimsSync(societyId, membershipId);
        return getMembership(societyId, membershipId);
    }

    @Transactional
    public MembershipResponse setSuspended(UUID societyId, UUID membershipId, boolean suspended) {
        requireFirebaseClaimsSyncConfigured();
        tenantSql.setTenant(societyId);
        lockSociety(societyId);
        if (suspended) {
            preserveSecretary(societyId, membershipId, false);
        }
        String newStatus = suspended ? "SUSPENDED" : "APPROVED";
        int updated = jdbcTemplate.update(
                """
                UPDATE society_membership
                SET status = ?, authorization_version = authorization_version + 1
                WHERE id = ? AND tenant_id = ? AND status = ?
                """,
                newStatus,
                membershipId,
                societyId,
                suspended ? "APPROVED" : "SUSPENDED");
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Member status could not be changed");
        }
        appendClaimsSync(societyId, membershipId);
        return getMembership(societyId, membershipId);
    }

    @Transactional
    public MembershipResponse suspendIfApproved(UUID societyId, UUID membershipId) {
        requireFirebaseClaimsSyncConfigured();
        tenantSql.setTenant(societyId);
        lockSociety(societyId);
        MembershipStatus currentStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM society_membership WHERE tenant_id = ? AND id = ? FOR UPDATE",
                (rs, rowNum) -> MembershipStatus.valueOf(rs.getString(1)),
                societyId,
                membershipId);
        if (currentStatus == MembershipStatus.SUSPENDED) {
            return getMembership(societyId, membershipId);
        }
        if (currentStatus != MembershipStatus.APPROVED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only approved occupants can be suspended");
        }
        preserveSecretary(societyId, membershipId, false);
        int updated = jdbcTemplate.update(
                "UPDATE society_membership SET status = 'SUSPENDED', "
                        + "authorization_version = authorization_version + 1 "
                        + "WHERE id = ? AND tenant_id = ? AND status = 'APPROVED'",
                membershipId,
                societyId);
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Member status could not be changed");
        }
        appendClaimsSync(societyId, membershipId);
        return getMembership(societyId, membershipId);
    }

    /** {@link #approve} after checking that the membership is still at {@code expectedVersion} (SOC-50). */
    @Transactional
    public MembershipResponse approve(
            UUID societyId,
            UUID membershipId,
            Set<Role> roles,
            String approverFirebaseUid,
            UUID selectedUnitId,
            long expectedVersion) {
        tenantSql.setTenant(societyId);
        requireVersion(societyId, membershipId, expectedVersion);
        return approve(societyId, membershipId, roles, approverFirebaseUid, selectedUnitId);
    }

    @Transactional
    public MembershipResponse reject(
            UUID societyId, UUID membershipId, String approverFirebaseUid, long expectedVersion) {
        tenantSql.setTenant(societyId);
        requireVersion(societyId, membershipId, expectedVersion);
        return reject(societyId, membershipId, approverFirebaseUid);
    }

    @Transactional
    public MembershipResponse assignRoles(UUID societyId, UUID membershipId, Set<Role> roles, long expectedVersion) {
        tenantSql.setTenant(societyId);
        requireVersion(societyId, membershipId, expectedVersion);
        return assignRoles(societyId, membershipId, roles);
    }

    @Transactional
    public MembershipResponse setSuspended(
            UUID societyId, UUID membershipId, boolean suspended, long expectedVersion) {
        tenantSql.setTenant(societyId);
        requireVersion(societyId, membershipId, expectedVersion);
        return setSuspended(societyId, membershipId, suspended);
    }

    @Transactional
    public MembershipResponse appointFirstSecretary(
            UUID societyId, UUID membershipId, String platformAdminUid, long expectedVersion) {
        tenantSql.setOperatorTenant(societyId);
        requireVersion(societyId, membershipId, expectedVersion);
        return appointFirstSecretary(societyId, membershipId, platformAdminUid);
    }

    /**
     * A membership's version is its {@code authorization_version}, which every approval, role change
     * and suspension raises. A membership this society cannot see is {@code 404}, as for one that does
     * not exist (docs/api/conventions.md section 2).
     */
    private void requireVersion(UUID societyId, UUID membershipId, long expectedVersion) {
        List<Long> current = jdbcTemplate.queryForList(
                "SELECT authorization_version FROM society_membership WHERE tenant_id = ? AND id = ? FOR UPDATE",
                Long.class,
                societyId,
                membershipId);
        if (current.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Membership was not found");
        }
        if (current.getFirst() != expectedVersion) {
            throw new StaleVersionException("membership", current.getFirst());
        }
    }

    @Transactional(readOnly = true)
    public MembershipResponse getMembership(UUID societyId, UUID membershipId) {
        tenantSql.setTenant(societyId);
        return jdbcTemplate.queryForObject(
                """
                SELECT id, status, roles::text AS roles, authorization_version, claims_sync_version
                FROM society_membership WHERE tenant_id = ? AND id = ?
                """,
                this::mapMembership,
                societyId,
                membershipId);
    }

    private MembershipType requirePendingMembership(UUID societyId, UUID membershipId) {
        List<MembershipType> memberships = jdbcTemplate.query(
                "SELECT membership_type FROM society_membership WHERE tenant_id = ? AND id = ? AND status = 'PENDING' FOR UPDATE",
                (rs, rowNum) -> MembershipType.valueOf(rs.getString(1)),
                societyId,
                membershipId);
        if (memberships.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pending membership request was not found");
        }
        return memberships.getFirst();
    }

    /**
     * A proposed unit is placed in a block only by an explicit {@code blockId} of this society. A wing typed
     * without one, in a society that has blocks, is refused rather than guessed from its name, because the
     * block is part of the unit's identity (SOC-18).
     */
    private void requireProposedBlock(UUID societyId, ProposedUnitDetails proposed) {
        if (proposed.blockId() != null) {
            if (!unitApplications.blockExists(societyId, proposed.blockId())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The block was not found in this society");
            }
            return;
        }
        if (proposed.wing() != null && !proposed.wing().isBlank() && unitApplications.hasBlocks(societyId)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "This society has blocks: choose the unit's block by blockId");
        }
    }

    private void validateUnitApplication(MembershipType membershipType, UnitApplicationRequest application) {
        if (membershipType == MembershipType.RESIDENT) {
            if (application == null || !application.hasExactlyOneUnitSelection() || application.relationship() == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Resident requests require one unit and a relationship");
            }
            if (application.relationship().needsExistingUnit() && application.unitId() == null) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "Family members and caretakers apply to an existing unit");
            }
        } else if (application != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Security guard and staff requests cannot include a unit");
        }
    }

    private void approveUnitApplication(UUID societyId, UUID membershipId, UUID selectedUnitId) {
        UnitApplicationDetails application = unitApplications.findForApproval(societyId, membershipId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Resident request has no unit application"));
        UUID unitId;
        if (application.unitId() != null && selectedUnitId != null && !application.unitId().equals(selectedUnitId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Approval cannot replace the requested unit");
        }
        if (application.unitId() == null && selectedUnitId == null) {
            if (application.blockId() == null && application.wing() != null && !application.wing().isBlank()
                    && unitApplications.hasBlocks(societyId)) {
                // An application from before blocks existed names a wing that matched none of them.
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "The proposed unit names no block; create the unit in its block and approve with its unitId");
            }
            try {
                unitId = unitApplications.createProposedUnit(societyId, application);
            } catch (DataIntegrityViolationException exception) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "A unit with this label already exists", exception);
            }
        } else {
            unitId = application.unitId() == null ? selectedUnitId : application.unitId();
            UnitLifecycleState state = unitApplications.lockUnitState(societyId, unitId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Selected unit is no longer available"));
            if (state == UnitLifecycleState.INACTIVE) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Inactive units cannot receive occupancy");
            }
            if (state == UnitLifecycleState.VACANT) {
                unitApplications.activateVacantUnit(societyId, unitId);
            }
        }
        if (application.relationship() == UnitRelationship.OWNER) {
            unitApplications.createOwnership(societyId, unitId, membershipId);
        }
        try {
            unitApplications.createOccupancy(societyId, unitId, membershipId, application.relationship().residence());
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Membership already has an active unit occupancy", exception);
        }
    }

    private PendingMembershipResponse pendingMembershipResponse(
            ResultSet rs, java.util.Map<UUID, UnitApplicationDetails> applicationDetails) throws SQLException {
        UUID membershipId = rs.getObject("id", UUID.class);
        UnitApplicationDetails details = applicationDetails.get(membershipId);
        UnitApplicationDetailsResponse application = details == null
                ? null
                : new UnitApplicationDetailsResponse(
                        details.unitId(),
                        details.unitLabel(),
                        details.wing(),
                        details.floorLabel(),
                        details.carpetAreaSqft(),
                        details.lifecycleState(),
                        details.relationship(),
                        details.unitId() == null,
                        details.blockId());
        return new PendingMembershipResponse(
                membershipId,
                MembershipType.valueOf(rs.getString("membership_type")),
                rs.getString("display_name"),
                details == null ? null : details.unitLabel(),
                phoneNumberProtector.decrypt(rs.getBytes("phone_number_cipher")),
                rs.getTimestamp("requested_at").toInstant(),
                application,
                rs.getLong("authorization_version"));
    }

    private static final Set<Role> STAFF_ROLES = Set.of(Role.FACILITY_MANAGER, Role.ACCOUNTANT);

    private Set<Role> validateRoles(MembershipType membershipType, Set<Role> roles) {
        if (roles == null || roles.isEmpty() || roles.stream().anyMatch(role -> !role.isAssignableToSocietyMembership())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "One or more requested roles cannot be assigned");
        }
        if (membershipType == MembershipType.RESIDENT && roles.contains(Role.GUARD)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Resident membership cannot receive the GUARD role");
        }
        if (membershipType == MembershipType.SECURITY_GUARD
                && !roles.equals(Set.of(Role.GUARD))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Security guard membership must have only the GUARD role");
        }
        if (membershipType == MembershipType.STAFF && !STAFF_ROLES.containsAll(roles)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Staff membership can hold only the FACILITY_MANAGER and ACCOUNTANT roles");
        }
        if (Role.combineAccountantWithChecker(roles)) {
            // SOC-51: an accountant drafts money commands and never approves or executes one, so the role
            // is never combined with a role that does.
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "ACCOUNTANT cannot be combined with SECRETARY, TREASURER, COMMITTEE_MEMBER or AUDITOR");
        }
        return Set.copyOf(new LinkedHashSet<>(roles));
    }

    /**
     * Makes {@code societyId} the society the person's token speaks for (SOC-15). It must be a society
     * where they hold an approved membership; otherwise it is not found. Their claims are rewritten for
     * that membership through the outbox.
     */
    @Transactional
    public SelectedSocietyResponse selectSociety(String firebaseUid, UUID societyId) {
        requireFirebaseClaimsSyncConfigured();
        tenantSql.setTenant(societyId);
        // Lock the person before the membership, the same order as FirebaseClaimsSyncHandler, so a switch
        // waits for a claims write already in flight and its own sync comes after it.
        jdbcTemplate.queryForList("SELECT id FROM identity_account WHERE firebase_uid = ? FOR UPDATE", UUID.class,
                firebaseUid);
        List<Map.Entry<UUID, Long>> approved = jdbcTemplate.query(
                """
                SELECT sm.id, sm.authorization_version FROM society_membership sm
                JOIN identity_account ia ON ia.id = sm.identity_id
                WHERE sm.tenant_id = ? AND ia.firebase_uid = ? AND sm.status = 'APPROVED'
                FOR UPDATE OF sm
                """,
                (rs, rowNum) -> Map.entry(rs.getObject("id", UUID.class), rs.getLong("authorization_version")),
                societyId,
                firebaseUid);
        if (approved.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No approved membership in this society");
        }
        jdbcTemplate.update(
                "UPDATE identity_account SET selected_society_id = ? WHERE firebase_uid = ?", societyId, firebaseUid);
        UUID membershipId = approved.getFirst().getKey();
        // The token speaks for another society until this sync runs, even if this membership was synchronized
        // while it was selected before.
        jdbcTemplate.update(
                "UPDATE society_membership SET claims_sync_version = 0 WHERE tenant_id = ? AND id = ?",
                societyId,
                membershipId);
        appendClaimsSync(societyId, membershipId);
        return new SelectedSocietyResponse(societyId, membershipId, approved.getFirst().getValue(), true);
    }

    /** The caller's pending, approved and suspended memberships in every society (SOC-15). */
    @Transactional(readOnly = true)
    public List<MyMembershipResponse> myMemberships(String firebaseUid) {
        List<Map.Entry<UUID, UUID>> identity = jdbcTemplate.query(
                "SELECT id, selected_society_id FROM identity_account WHERE firebase_uid = ?",
                (rs, rowNum) -> new java.util.AbstractMap.SimpleEntry<>(
                        rs.getObject("id", UUID.class), rs.getObject("selected_society_id", UUID.class)),
                firebaseUid);
        if (identity.isEmpty()) {
            return List.of();
        }
        UUID selected = identity.getFirst().getValue();
        return jdbcTemplate.query(
                "SELECT * FROM identity_memberships(?)",
                (rs, rowNum) -> new MyMembershipResponse(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("society_name"),
                        rs.getObject("membership_id", UUID.class),
                        MembershipType.valueOf(rs.getString("membership_type")),
                        MembershipStatus.valueOf(rs.getString("status")),
                        readRoles(rs.getString("roles")),
                        List.of((String[]) rs.getArray("unit_labels").getArray()),
                        rs.getObject("tenant_id", UUID.class).equals(selected)),
                identity.getFirst().getKey());
    }

    private void appendClaimsSync(UUID societyId, UUID membershipId) {
        JsonNode payload = jsonMapper.createObjectNode().put("membershipId", membershipId.toString());
        outboxWriter.append(new OutboxEvent(societyId, CLAIMS_SYNC_EVENT, payload));
    }

    private void requireFirebaseClaimsSyncConfigured() {
        if (!firebaseClaimsClient.isConfigured()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Firebase Admin credentials are required for membership changes");
        }
    }

    private void requirePhoneProtectionConfigured() {
        if (!phoneNumberProtector.isConfigured()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Phone contact encryption is not configured");
        }
    }

    private void preserveSecretary(UUID societyId, UUID membershipId, boolean remainsSecretary) {
        if (remainsSecretary) {
            return;
        }
        String secretaryRoleJson = writeJson(Set.of(Role.SECRETARY));
        Integer otherSecretaries = jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM society_membership
                WHERE tenant_id = ? AND id <> ? AND status = 'APPROVED' AND roles @> ?::jsonb
                """,
                Integer.class,
                societyId,
                membershipId,
                secretaryRoleJson);
        Integer targetIsSecretary = jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM society_membership
                WHERE tenant_id = ? AND id = ? AND status = 'APPROVED' AND roles @> ?::jsonb
                """,
                Integer.class,
                societyId,
                membershipId,
                secretaryRoleJson);
        if (targetIsSecretary != null && targetIsSecretary == 1 && (otherSecretaries == null || otherSecretaries == 0)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A society must retain at least one secretary");
        }
    }

    private void lockSociety(UUID societyId) {
        if (jdbcTemplate.queryForList("SELECT id FROM society WHERE id = ? FOR UPDATE", UUID.class, societyId)
                .isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Society was not found");
        }
    }

    private MembershipResponse mapMembership(ResultSet rs, int rowNum) throws SQLException {
        return new MembershipResponse(
                rs.getObject("id", UUID.class),
                MembershipStatus.valueOf(rs.getString("status")),
                readRoles(rs.getString("roles")),
                rs.getLong("authorization_version"),
                rs.getLong("claims_sync_version") >= rs.getLong("authorization_version"));
    }

    Set<Role> readRoles(String json) {
        try {
            JsonNode roles = jsonMapper.readTree(json);
            Set<Role> values = new LinkedHashSet<>();
            roles.forEach(value -> Role.fromClaim(value.asString()).ifPresent(values::add));
            return Set.copyOf(values);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Stored membership roles are invalid", exception);
        }
    }

    private String writeJson(Set<Role> roles) {
        try {
            return jsonMapper.writeValueAsString(roles.stream().map(Role::name).sorted().toList());
        } catch (JacksonException exception) {
            throw new IllegalStateException("Could not serialize membership roles", exception);
        }
    }

    private record ChangedMembership(UUID identityId, long authorizationVersion) {}
}
