package com.societix.platform.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.TestcontainersConfiguration;
import com.societix.platform.identity.api.MembershipResponse;
import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.domain.UnitRelationship;
import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.platform.outbox.OutboxMessage;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

// These tests drive claims sync themselves; the outbox poller would call the shared claims mock on its own thread.
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class MembershipServiceIT {

    private final MembershipService memberships;
    private final MembershipAuthorizationService authorization;
    private final SocietyOnboardingService societies;
    private final FirebaseClaimsSyncHandler claimsSync;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;
    private final JsonMapper jsonMapper;
    private final MockMvc mockMvc;

    @Autowired
    private com.societix.platform.identity.domain.PhoneNumberProtector phoneNumberProtector;

    @MockitoBean
    private FirebaseClaimsClient firebaseClaims;

    @Autowired
    MembershipServiceIT(
            MembershipService memberships,
            MembershipAuthorizationService authorization,
            SocietyOnboardingService societies,
            FirebaseClaimsSyncHandler claimsSync,
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            JsonMapper jsonMapper,
            MockMvc mockMvc) {
        this.memberships = memberships;
        this.authorization = authorization;
        this.societies = societies;
        this.claimsSync = claimsSync;
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = new TransactionTemplate(transactionManager);
        this.jsonMapper = jsonMapper;
        this.mockMvc = mockMvc;
    }

    @BeforeEach
    void configureFirebaseClaimsClient() {
        org.mockito.Mockito.when(firebaseClaims.isConfigured()).thenReturn(true);
    }

    @Test
    void membershipApprovalSuspensionAndReactivationEnforceStatusAndVersions() {
        UUID societyId = createSociety();
        String firebaseUid = "lifecycle-user-" + UUID.randomUUID();
        UUID unitId = UUID.randomUUID();
        transactions.executeWithoutResult(transaction -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            jdbcTemplate.update(
                    "INSERT INTO society_unit(id, tenant_id, unit_label, lifecycle_state) VALUES (?, ?, ?, 'VACANT')",
                    unitId, societyId, "A-101");
        });
        MembershipResponse pending = memberships.requestMembership(
                firebaseUid, "+919876543210", societyId, MembershipType.RESIDENT,
                new UnitApplicationRequest(unitId, null, UnitRelationship.TENANT), "Test Member", null);

        assertThat(pending.status()).isEqualTo(MembershipStatus.PENDING);
        assertThat(authorization.hasCurrentApprovedMembership(firebaseUid, identityId(firebaseUid), societyId, 0))
                .isFalse();

        MembershipResponse approved = memberships.approve(
                societyId, pending.membershipId(), Set.of(Role.OWNER), "secretary-uid");
        String occupancyState = transactions.execute(transaction -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbcTemplate.queryForObject(
                    "SELECT su.lifecycle_state || ':' || uo.relationship FROM unit_occupancy uo "
                            + "JOIN society_unit su ON su.tenant_id = uo.tenant_id AND su.id = uo.unit_id "
                            + "WHERE uo.tenant_id = ? AND uo.membership_id = ? AND uo.ended_at IS NULL",
                    String.class, societyId, pending.membershipId());
        });
        assertThat(occupancyState).isEqualTo("ACTIVE:TENANT");
        UUID userId = identityId(firebaseUid);
        assertThat(approved.status()).isEqualTo(MembershipStatus.APPROVED);
        assertThat(approved.authorizationVersion()).isEqualTo(1);
        assertThat(authorization.hasCurrentApprovedMembership(firebaseUid, userId, societyId, 1)).isTrue();
        assertThat(authorization.hasCurrentApprovedMembership(firebaseUid, userId, societyId, 0)).isFalse();

        MembershipResponse suspended = memberships.setSuspended(societyId, pending.membershipId(), true);
        assertThat(suspended.status()).isEqualTo(MembershipStatus.SUSPENDED);
        assertThat(suspended.authorizationVersion()).isEqualTo(2);
        assertThat(authorization.hasCurrentApprovedMembership(firebaseUid, userId, societyId, 1)).isFalse();
        assertThat(authorization.hasCurrentApprovedMembership(firebaseUid, userId, societyId, 2)).isFalse();

        MembershipResponse reactivated = memberships.setSuspended(societyId, pending.membershipId(), false);
        assertThat(reactivated.status()).isEqualTo(MembershipStatus.APPROVED);
        assertThat(reactivated.authorizationVersion()).isEqualTo(3);
        assertThat(authorization.hasCurrentApprovedMembership(firebaseUid, userId, societyId, 1)).isFalse();
        assertThat(authorization.hasCurrentApprovedMembership(firebaseUid, userId, societyId, 3)).isTrue();
    }

    @Test
    void approvingProposedUnitCreatesItsDetailsAndOwnerOccupancy() {
        UUID societyId = createSociety();
        ProposedUnitDetails proposed = new ProposedUnitDetails(
                "B-204", "East", "2", java.math.BigDecimal.valueOf(812.50));
        MembershipResponse pending = memberships.requestMembership(
                "proposed-owner-" + UUID.randomUUID(), "+919876543212", societyId, MembershipType.RESIDENT,
                new UnitApplicationRequest(null, proposed, UnitRelationship.OWNER), "Test Member", null);

        MembershipResponse approved = memberships.approve(
                societyId, pending.membershipId(), Set.of(Role.OWNER), "secretary-uid");
        var savedUnit = transactions.execute(transaction -> {
            setTenant(societyId);
            return jdbcTemplate.queryForMap(
                    "SELECT su.id, su.unit_label, su.wing, su.floor_label, su.carpet_area_sqft, uo.relationship "
                            + "FROM society_unit su JOIN unit_occupancy uo "
                            + "ON uo.tenant_id = su.tenant_id AND uo.unit_id = su.id "
                            + "WHERE su.tenant_id = ? AND uo.membership_id = ? AND uo.ended_at IS NULL",
                    societyId, pending.membershipId());
        });

        assertThat(approved.status()).isEqualTo(MembershipStatus.APPROVED);
        assertThat(savedUnit.get("unit_label")).isEqualTo("B-204");
        assertThat(savedUnit.get("wing")).isEqualTo("East");
        assertThat(savedUnit.get("floor_label")).isEqualTo("2");
        assertThat((java.math.BigDecimal) savedUnit.get("carpet_area_sqft"))
                .isEqualByComparingTo("812.50");
        assertThat(savedUnit.get("relationship")).isEqualTo("OWNER_RESIDENT");
        Integer share = transactions.execute(transaction -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT share_basis_points FROM unit_ownership WHERE tenant_id = ? AND membership_id = ? AND ends_on IS NULL",
                    Integer.class, societyId, pending.membershipId());
        });
        assertThat(share).as("the only owner owns the whole unit (SOC-17)").isEqualTo(10000);
    }

    @Test
    void secretaryCanLinkDuplicateProposedFlatToExistingUnitDuringApproval() throws Exception {
        UUID societyId = createSociety();
        ProposedUnitDetails flat = new ProposedUnitDetails(
                "C-301", "C", "3", java.math.BigDecimal.valueOf(910));
        String secretaryUid = "unit-secretary-" + UUID.randomUUID();
        MembershipResponse secretaryPending = memberships.requestMembership(
                secretaryUid, "+919876543213", societyId, MembershipType.RESIDENT,
                new UnitApplicationRequest(null, flat, UnitRelationship.OWNER), "Test Member", null);
        MembershipResponse secretary = memberships.approve(
                societyId, secretaryPending.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        UUID unitId = transactions.execute(transaction -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT id FROM society_unit WHERE tenant_id = ? AND unit_label = ?",
                    UUID.class, societyId, "C-301");
        });

        String applicantUid = "co-owner-" + UUID.randomUUID();
        MembershipResponse applicant = memberships.requestMembership(
                applicantUid, "+919876543214", societyId, MembershipType.RESIDENT,
                new UnitApplicationRequest(null, flat, UnitRelationship.OWNER), "Test Member", null);

        mockMvc.perform(post("/api/v1/membership-requests/{membershipId}/approve", applicant.membershipId())
                        .with(secretaryToken(secretaryUid, societyId, secretary.authorizationVersion()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roles\":[\"OWNER\"],\"unitId\":\"" + unitId + "\",\"expectedVersion\":"
                                + applicant.authorizationVersion() + "}"))
                .andExpect(status().isOk());
        assertThat(activeUnitId(societyId, applicant.membershipId())).isEqualTo(unitId);
    }

    @Test
    void rejectedResidentRequestCreatesNoUnitOrOccupancy() {
        UUID societyId = createSociety();
        MembershipResponse pending = memberships.requestMembership(
                "rejected-unit-user-" + UUID.randomUUID(), "+919876543215", societyId, MembershipType.RESIDENT,
                new UnitApplicationRequest(null,
                        new ProposedUnitDetails("REJECTED-1", "R", "1", java.math.BigDecimal.valueOf(700)),
                        UnitRelationship.OWNER), "Test Member", null);

        assertThat(memberships.reject(societyId, pending.membershipId(), "secretary-uid").status())
                .isEqualTo(MembershipStatus.REJECTED);
        assertThat(countUnits(societyId)).isZero();
        assertThat(countOccupancies(societyId, pending.membershipId())).isZero();
    }

    @Test
    void anApprovalThatCannotCreateItsProposedUnitLeavesTheMembershipPending() {
        UUID societyId = createSociety();
        UUID existingUnitId = createUnit(societyId, "EXISTING-1", "ACTIVE");
        MembershipResponse pending = memberships.requestMembership(
                "atomic-approval-user-" + UUID.randomUUID(), "+919876543216", societyId, MembershipType.RESIDENT,
                new UnitApplicationRequest(null,
                        new ProposedUnitDetails("ROLLBACK-1", "R", "1", java.math.BigDecimal.valueOf(700)),
                        UnitRelationship.OWNER), "Test Member", null);
        // Another approval created a unit with the proposed label in the meantime. Since SOC-17 a member
        // may live in several units, so a clash on the label is what makes this approval fail now.
        createUnit(societyId, "ROLLBACK-1", "ACTIVE");

        assertThatThrownBy(() -> memberships.approve(
                        societyId, pending.membershipId(), Set.of(Role.OWNER), "secretary-uid"))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        assertThat(memberships.getMembership(societyId, pending.membershipId()).status())
                .isEqualTo(MembershipStatus.PENDING);
        assertThat(countUnitsWithLabel(societyId, "ROLLBACK-1")).isEqualTo(1);
        assertThat(countOccupancies(societyId, pending.membershipId())).isZero();
        assertThat(existingUnitId).isNotNull();
    }

    @Test
    void aMembershipRequestMustCarryADisplayNameOfAtMost120Characters() throws Exception {
        UUID societyId = createSociety();
        RequestPostProcessor phoneToken = phoneToken("name-user-" + UUID.randomUUID());
        for (String nameField : List.of("", ",\"displayName\":\"   \"", ",\"displayName\":\"" + "x".repeat(121) + "\"")) {
            mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"societyId\":\"" + societyId + "\",\"membershipType\":\"SECURITY_GUARD\""
                                    + nameField + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        }
        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + societyId + "\",\"membershipType\":\"SECURITY_GUARD\","
                                + "\"displayName\":\"" + "x".repeat(120) + "\",\"email\":\"not-an-email\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + societyId + "\",\"membershipType\":\"SECURITY_GUARD\","
                                + "\"displayName\":\"" + "x".repeat(120) + "\"}"))
                .andExpect(status().isAccepted());
    }

    @Test
    void pendingAndManagedMembersShowTheirNameAndUnitLabel() throws Exception {
        UUID societyId = createSociety();
        UUID unitId = createUnit(societyId, "B-1204", "ACTIVE");
        String firebaseUid = "named-user-" + UUID.randomUUID();
        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken(firebaseUid))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + societyId + "\",\"membershipType\":\"RESIDENT\","
                                + "\"displayName\":\"  Asha Rao  \",\"email\":\"asha@example.test\","
                                + "\"unitApplication\":{\"unitId\":\"" + unitId + "\",\"relationship\":\"OWNER\"}}"))
                .andExpect(status().isAccepted());

        var pending = memberships.pendingMemberships(societyId, null, 10).items();
        assertThat(pending).singleElement().satisfies(request -> {
            assertThat(request.displayName()).isEqualTo("Asha Rao");
            assertThat(request.unitLabel()).isEqualTo("B-1204");
        });

        memberships.approve(societyId, pending.getFirst().membershipId(), Set.of(Role.OWNER), "secretary-uid");

        var managed = memberships.approvedMemberships(societyId, null, 10).items();
        assertThat(managed).singleElement().satisfies(member -> {
            assertThat(member.displayName()).isEqualTo("Asha Rao");
            assertThat(member.nameVerified()).isTrue();
            assertThat(member.unitLabels()).containsExactly("B-1204");
        });
    }

    @Test
    void theEmailIsStoredEncryptedAndTheNameIsRequiredByTheDatabase() {
        UUID societyId = createSociety();
        String firebaseUid = "email-user-" + UUID.randomUUID();
        MembershipResponse pending = memberships.requestMembership(
                firebaseUid, "+919876543210", societyId, MembershipType.SECURITY_GUARD, null,
                "Ravi Kumar", "ravi@example.test");

        byte[] cipher = transactions.execute(status -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT email_cipher FROM society_membership WHERE id = ?", byte[].class, pending.membershipId());
        });
        assertThat(new String(cipher, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("ravi@example.test");
        assertThat(phoneNumberProtector.decryptEmail(cipher)).isEqualTo("ravi@example.test");
        assertThatThrownBy(() -> phoneNumberProtector.decrypt(cipher))
                .as("an email cipher cannot be read as a phone number")
                .isInstanceOf(IllegalStateException.class);

        MembershipResponse noEmail = memberships.requestMembership(
                "no-email-" + UUID.randomUUID(), "+919876543210", societyId, MembershipType.SECURITY_GUARD, null,
                "Meena Iyer", null);
        Boolean emailMissing = transactions.execute(status -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT email_cipher IS NULL FROM society_membership WHERE id = ?", Boolean.class, noEmail.membershipId());
        });
        assertThat(emailMissing).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                        "SELECT is_nullable FROM information_schema.columns "
                                + "WHERE table_name = 'society_membership' AND column_name = 'display_name'",
                        String.class))
                .isEqualTo("NO");
    }

    @Test
    void residentAndGuardRequestShapesAreValidatedAsProblemDetails() throws Exception {
        UUID societyId = createSociety();
        UUID unitId = createUnit(societyId, "VALIDATION-1", "ACTIVE");
        RequestPostProcessor phoneToken = phoneToken("validation-user-" + UUID.randomUUID());

        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + societyId + "\",\"membershipType\":\"RESIDENT\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));

        String selectedUnit = "\"unitApplication\":{\"unitId\":\"" + unitId
                + "\",\"relationship\":\"OWNER\"}";
        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + societyId + "\",\"displayName\":\"Test Member\",\"membershipType\":\"SECURITY_GUARD\"," + selectedUnit + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));

        String bothSelections = "\"unitApplication\":{\"unitId\":\"" + unitId
                + "\",\"proposedUnit\":{\"unitLabel\":\"OTHER-1\"},\"relationship\":\"OWNER\"}";
        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + societyId + "\",\"displayName\":\"Test Member\",\"membershipType\":\"RESIDENT\"," + bothSelections + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
    }

    @Test
    void inactiveUnitIsRejectedAtRequestAndApproval() throws Exception {
        UUID societyId = createSociety();
        UUID inactiveUnitId = createUnit(societyId, "INACTIVE-1", "INACTIVE");
        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken("inactive-request-" + UUID.randomUUID()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(residentRequestJson(societyId, inactiveUnitId)))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        assertThat(countMembershipApplications(societyId)).isZero();

        UUID activeUnitId = createUnit(societyId, "BECOMES-INACTIVE", "ACTIVE");
        MembershipResponse pending = memberships.requestMembership(
                "inactive-approval-" + UUID.randomUUID(), "+919876543217", societyId, MembershipType.RESIDENT,
                new UnitApplicationRequest(activeUnitId, null, UnitRelationship.TENANT), "Test Member", null);
        setUnitState(societyId, activeUnitId, "INACTIVE");

        assertThatThrownBy(() -> memberships.approve(
                        societyId, pending.membershipId(), Set.of(Role.TENANT), "secretary-uid"))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(memberships.getMembership(societyId, pending.membershipId()).status())
                .isEqualTo(MembershipStatus.PENDING);
        assertThat(countOccupancies(societyId, pending.membershipId())).isZero();
    }

    @Test
    void crossTenantUnitRequestReturnsNotFoundAndPendingListIsTenantScoped() throws Exception {
        UUID societyA = createSociety();
        UUID societyB = createSociety();
        createUnit(societyA, "A-UNIT", "ACTIVE");
        UUID unitB = createUnit(societyB, "B-UNIT", "ACTIVE");
        MembershipResponse pendingB = memberships.requestMembership(
                "tenant-b-pending-" + UUID.randomUUID(), "+919876543218", societyB, MembershipType.RESIDENT,
                new UnitApplicationRequest(unitB, null, UnitRelationship.OWNER), "Test Member", null);

        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken("tenant-a-cross-request-" + UUID.randomUUID()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(residentRequestJson(societyA, unitB)))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND"));

        assertThat(countMembershipApplications(societyA)).isZero();
        assertThat(memberships.pendingMemberships(societyA, null, 100).items()).extracting(response -> response.membershipId())
                .doesNotContain(pendingB.membershipId());
        assertThat(memberships.pendingMemberships(societyB, null, 100).items()).extracting(response -> response.membershipId())
                .contains(pendingB.membershipId());
    }

    @Test
    void pendingMembershipListIncludesAssociatedUnitApplication() {
        UUID societyId = createSociety();
        UUID unitId = createUnit(societyId, "PENDING-UNIT", "ACTIVE");
        MembershipResponse pending = memberships.requestMembership(
                "pending-unit-" + UUID.randomUUID(), "+919876543219", societyId, MembershipType.RESIDENT,
                new UnitApplicationRequest(unitId, null, UnitRelationship.TENANT), "Test Member", null);

        var listed = memberships.pendingMemberships(societyId, null, 100).items().stream()
                .filter(response -> response.membershipId().equals(pending.membershipId()))
                .findFirst()
                .orElseThrow();
        assertThat(listed.unitApplication()).isNotNull();
        assertThat(listed.unitApplication().unitId()).isEqualTo(unitId);
        assertThat(listed.unitApplication().relationship()).isEqualTo(UnitRelationship.TENANT);
    }

    @Test
    void staleSecretaryTokenIsRejectedByProtectedHttpEndpointAfterSuspension() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "secretary-" + UUID.randomUUID();
        MembershipResponse requested = memberships.requestMembership(
                secretaryUid, "+919876543210", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        MembershipResponse approved = memberships.approve(
                societyId, requested.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        String backupUid = "backup-secretary-" + UUID.randomUUID();
        MembershipResponse backupPending = memberships.requestMembership(
                backupUid, "+919876543211", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        memberships.approve(
                societyId, backupPending.membershipId(), Set.of(Role.SECRETARY), secretaryUid);
        UUID userId = identityId(secretaryUid);
        var secretaryToken = jwt().jwt(token -> token
                        .subject(secretaryUid)
                        .claim("userId", userId.toString())
                        .claim("tenantId", societyId.toString())
                        .claim("authorizationVersion", approved.authorizationVersion())
                        .claim("membershipAuthorizationVersion", approved.authorizationVersion())
                        .claim("roles", List.of(Role.SECRETARY.name())))
                .authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_SECRETARY"));

        mockMvc.perform(get("/api/v1/membership-requests/pending").with(secretaryToken))
                .andExpect(status().isOk());

        memberships.setSuspended(societyId, requested.membershipId(), true);
        mockMvc.perform(get("/api/v1/membership-requests/pending").with(secretaryToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void firstSecretaryAppointmentAndLastSecretaryProtectionWork() {
        UUID societyId = createSociety();
        String firstUid = "first-secretary-" + UUID.randomUUID();
        MembershipResponse firstPending = memberships.requestMembership(
                firstUid, "+919876543210", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        assertThat(memberships.firstSecretaryCandidates(societyId, null, 100).items())
                .extracting(candidate -> candidate.membershipId())
                .contains(firstPending.membershipId());

        MembershipResponse firstSecretary = memberships.appointFirstSecretary(societyId, firstPending.membershipId(), "platform-admin");
        assertThat(firstSecretary.status()).isEqualTo(MembershipStatus.APPROVED);
        assertThat(firstSecretary.roles()).containsExactlyInAnyOrder(Role.SECRETARY);

        assertThatThrownBy(() -> memberships.assignRoles(
                        societyId, firstPending.membershipId(), Set.of(Role.OWNER)))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> memberships.setSuspended(societyId, firstPending.membershipId(), true))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        String secondUid = "second-resident-" + UUID.randomUUID();
        MembershipResponse secondPending = memberships.requestMembership(
                secondUid, "+919876543211", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        MembershipResponse secondApproved = memberships.approve(
                societyId, secondPending.membershipId(), Set.of(Role.OWNER), "secretary-uid");
        assertThat(memberships
                        .assignRoles(societyId, secondPending.membershipId(), Set.of(Role.SECRETARY))
                        .authorizationVersion())
                .isEqualTo(secondApproved.authorizationVersion() + 1);
        assertThat(memberships.assignRoles(societyId, firstPending.membershipId(), Set.of(Role.OWNER)).roles())
                .containsExactlyInAnyOrder(Role.OWNER);
    }

    @Test
    void rejectionClearsPendingRequestAndMembershipClaimsSyncUsesCurrentDatabaseState() {
        UUID societyId = createSociety();
        String rejectedUid = "rejected-user-" + UUID.randomUUID();
        MembershipResponse rejectedRequest = memberships.requestMembership(
                rejectedUid, "+919876543210", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        assertThat(memberships.reject(societyId, rejectedRequest.membershipId(), "secretary-uid").status())
                .isEqualTo(MembershipStatus.REJECTED);

        String approvedUid = "claims-user-" + UUID.randomUUID();
        MembershipResponse pending = memberships.requestMembership(
                approvedUid, "+919876543211", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        MembershipResponse approved = memberships.approve(
                societyId, pending.membershipId(), Set.of(Role.OWNER), "secretary-uid");
        var payload = jsonMapper.createObjectNode().put("membershipId", pending.membershipId().toString());
        transactions.executeWithoutResult(transaction -> {
            jdbcTemplate.queryForObject(
                    "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            claimsSync.handle(new OutboxMessage(
                    UUID.randomUUID(), societyId, MembershipService.CLAIMS_SYNC_EVENT, payload, Instant.now()));
        });

        verify(firebaseClaims).setCustomClaims(
                org.mockito.ArgumentMatchers.eq(approvedUid),
                argThat(claims -> claims.get("userId").equals(identityId(approvedUid).toString())
                        && claims.get("tenantId").equals(societyId.toString())
                        && claims.get("membershipAuthorizationVersion").equals(approved.authorizationVersion())
                        && claims.get("roles").equals(List.of(Role.OWNER.name()))));
        assertThat(memberships.getMembership(societyId, pending.membershipId()).claimsSynchronized()).isTrue();
    }

    @Test
    void pendingMembershipClaimsHaveNoSocietyRoleOrTenantContext() {
        UUID societyId = createSociety();
        String firebaseUid = "pending-claims-user-" + UUID.randomUUID();
        MembershipResponse pending = memberships.requestMembership(
                firebaseUid, "+919876543210", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        var payload = jsonMapper.createObjectNode().put("membershipId", pending.membershipId().toString());

        transactions.executeWithoutResult(transaction -> {
            jdbcTemplate.queryForObject(
                    "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            claimsSync.handle(new OutboxMessage(
                    UUID.randomUUID(), societyId, MembershipService.CLAIMS_SYNC_EVENT, payload, Instant.now()));
        });

        verify(firebaseClaims).setCustomClaims(
                org.mockito.ArgumentMatchers.eq(firebaseUid),
                argThat(claims -> claims.get("roles").equals(List.of())
                        && !claims.containsKey("tenantId")
                        && !claims.containsKey("membershipAuthorizationVersion")));
    }

    @Test
    void claimsSyncIgnoresUnknownStoredRolesAndContinues() {
        UUID societyId = createSociety();
        String firebaseUid = "unknown-role-claims-user-" + UUID.randomUUID();
        MembershipResponse pending = memberships.requestMembership(
                firebaseUid, "+919876543210", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        MembershipResponse approved = memberships.approve(
                societyId, pending.membershipId(), Set.of(Role.OWNER), "secretary-uid");
        var payload = jsonMapper.createObjectNode().put("membershipId", pending.membershipId().toString());

        transactions.executeWithoutResult(transaction -> {
            jdbcTemplate.queryForObject(
                    "select set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            jdbcTemplate.update(
                    "UPDATE society_membership SET roles = ?::jsonb WHERE tenant_id = ? AND id = ?",
                    "[\"OWNER\",\"FUTURE_ROLE\"]",
                    societyId,
                    pending.membershipId());
            claimsSync.handle(new OutboxMessage(
                    UUID.randomUUID(), societyId, MembershipService.CLAIMS_SYNC_EVENT, payload, Instant.now()));
        });

        verify(firebaseClaims).setCustomClaims(
                org.mockito.ArgumentMatchers.eq(firebaseUid),
                argThat(claims -> claims.get("roles").equals(List.of(Role.OWNER.name()))));
        assertThat(memberships.getMembership(societyId, pending.membershipId()).roles())
                .containsExactlyInAnyOrder(Role.OWNER);
        assertThat(approved.authorizationVersion()).isEqualTo(1);
    }

    @Test
    void roleAssignmentEndpointRejectsPlatformAdminAndUnknownRoles() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "role-assignment-secretary-" + UUID.randomUUID();
        MembershipResponse secretaryPending = memberships.requestMembership(
                secretaryUid, "+919876543210", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        MembershipResponse secretary = memberships.approve(
                societyId, secretaryPending.membershipId(), Set.of(Role.SECRETARY), "platform-admin");

        String residentUid = "role-assignment-resident-" + UUID.randomUUID();
        MembershipResponse residentPending = memberships.requestMembership(
                residentUid, "+919876543211", societyId, MembershipType.RESIDENT, residentUnitRequest(), "Test Member", null);
        memberships.approve(societyId, residentPending.membershipId(), Set.of(Role.OWNER), secretaryUid);

        RequestPostProcessor secretaryToken = jwt()
                .jwt(token -> token.subject(secretaryUid)
                        .claim("userId", identityId(secretaryUid).toString())
                        .claim("tenantId", societyId.toString())
                        .claim("authorizationVersion", secretary.authorizationVersion())
                        .claim("membershipAuthorizationVersion", secretary.authorizationVersion())
                        .claim("roles", List.of(Role.SECRETARY.name())))
                .authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                        Role.SECRETARY.authority()));

        mockMvc.perform(put("/api/v1/memberships/{membershipId}/roles", residentPending.membershipId())
                        .with(secretaryToken)
                        .contentType("application/json")
                        .content("{\"roles\":[\"PLATFORM_ADMIN\"]}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/v1/memberships/{membershipId}/roles", residentPending.membershipId())
                        .with(secretaryToken)
                        .contentType("application/json")
                        .content("{\"roles\":[\"UNKNOWN_ROLE\"]}"))
                .andExpect(status().isBadRequest());
    }

    private UnitApplicationRequest residentUnitRequest() {
        return new UnitApplicationRequest(
                null,
                new ProposedUnitDetails("Flat " + UUID.randomUUID(), "A", "1", java.math.BigDecimal.valueOf(900)),
                UnitRelationship.OWNER);
    }

    private RequestPostProcessor phoneToken(String firebaseUid) {
        return jwt().jwt(token -> token.subject(firebaseUid)
                        .claim("phone_number", "+919876543210")
                        .claim("firebase", Map.of("sign_in_provider", "phone")));
    }

    private RequestPostProcessor secretaryToken(String firebaseUid, UUID societyId, long authorizationVersion) {
        return jwt().jwt(token -> token.subject(firebaseUid)
                        .claim("userId", identityId(firebaseUid).toString())
                        .claim("tenantId", societyId.toString())
                        .claim("authorizationVersion", authorizationVersion)
                        .claim("membershipAuthorizationVersion", authorizationVersion)
                        .claim("roles", List.of(Role.SECRETARY.name())))
                .authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                        Role.SECRETARY.authority()));
    }

    private String residentRequestJson(UUID societyId, UUID unitId) {
        return "{\"societyId\":\"" + societyId + "\",\"membershipType\":\"RESIDENT\",\"displayName\":\"Test Member\","
                + "\"unitApplication\":{\"unitId\":\"" + unitId + "\",\"relationship\":\"OWNER\"}}";
    }

    private UUID createUnit(UUID societyId, String label, String lifecycleState) {
        UUID unitId = UUID.randomUUID();
        transactions.executeWithoutResult(transaction -> {
            setTenant(societyId);
            jdbcTemplate.update("INSERT INTO society_unit (id, tenant_id, unit_label, lifecycle_state) "
                            + "VALUES (?, ?, ?, ?)",
                    unitId, societyId, label, lifecycleState);
        });
        return unitId;
    }

    private void setUnitState(UUID societyId, UUID unitId, String lifecycleState) {
        transactions.executeWithoutResult(transaction -> {
            setTenant(societyId);
            jdbcTemplate.update("UPDATE society_unit SET lifecycle_state = ? WHERE tenant_id = ? AND id = ?",
                    lifecycleState, societyId, unitId);
        });
    }

    private UUID activeUnitId(UUID societyId, UUID membershipId) {
        return transactions.execute(transaction -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT unit_id FROM unit_occupancy WHERE tenant_id = ? AND membership_id = ? AND ended_at IS NULL",
                    UUID.class, societyId, membershipId);
        });
    }

    private void setTenant(UUID societyId) {
        jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
    }

    private int countUnits(UUID societyId) {
        return transactions.execute(transaction -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject("SELECT count(*) FROM society_unit WHERE tenant_id = ?", Integer.class, societyId);
        });
    }

    private int countUnitsWithLabel(UUID societyId, String unitLabel) {
        return transactions.execute(transaction -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM society_unit WHERE tenant_id = ? AND unit_label = ?",
                    Integer.class, societyId, unitLabel);
        });
    }

    private int countOccupancies(UUID societyId, UUID membershipId) {
        return transactions.execute(transaction -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM unit_occupancy WHERE tenant_id = ? AND membership_id = ?",
                    Integer.class, societyId, membershipId);
        });
    }

    private int countMembershipApplications(UUID societyId) {
        return transactions.execute(transaction -> {
            setTenant(societyId);
            return jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM unit_application WHERE tenant_id = ?", Integer.class, societyId);
        });
    }

    private UUID createSociety() {
        return societies.onboard(new CreateSocietyRequest(
                        "Membership Test " + UUID.randomUUID(), "1 Test Road", "MH"))
                .getId();
    }

    private UUID identityId(String firebaseUid) {
        return jdbcTemplate.queryForObject("SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, firebaseUid);
    }
}
