package com.societix.platform.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.TestcontainersConfiguration;
import com.societix.platform.identity.api.MembershipResponse;
import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.domain.UnitRelationship;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class UnitAdministrationIT {

    private final MembershipService memberships;
    private final SocietyOnboardingService societies;
    private final UnitAdministrationService units;
    private final MembershipAuthorizationService membershipAuthorization;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final MockMvc mockMvc;

    @MockitoBean
    private FirebaseClaimsClient firebaseClaims;

    @Autowired
    UnitAdministrationIT(
            MembershipService memberships,
            SocietyOnboardingService societies,
            UnitAdministrationService units,
            MembershipAuthorizationService membershipAuthorization,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            MockMvc mockMvc) {
        this.memberships = memberships;
        this.societies = societies;
        this.units = units;
        this.membershipAuthorization = membershipAuthorization;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.mockMvc = mockMvc;
    }

    @BeforeEach
    void configureClaimsClient() {
        // The outbox poller runs in this context and can call the mock's setCustomClaims at any moment, which
        // confuses when(...) stubbing; doReturn stubs without calling the mock.
        org.mockito.Mockito.doReturn(true).when(firebaseClaims).isConfigured();
    }

    @Test
    void secretaryCanListAndEditUnitDetails() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "unit-secretary-" + UUID.randomUUID();
        MembershipResponse pending = requestResident(societyId, secretaryUid, "A-101");
        memberships.approve(societyId, pending.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        UUID unitId = units.list(societyId, 0, 50).items().getFirst().unitId();
        RequestPostProcessor secretary = secretaryToken(societyId, secretaryUid, pending.membershipId());

        mockMvc.perform(get("/api/v1/units").with(secretary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].unitLabel").value("A-101"));
        mockMvc.perform(get("/api/v1/units?size=101").with(secretary))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        mockMvc.perform(put("/api/v1/units/{unitId}", unitId)
                        .with(secretary)
                        .contentType("application/json")
                        .content("""
                                {"unitLabel":"A-101-R","wing":"A","floorLabel":"1","carpetAreaSqft":925.50,"expectedVersion":%d}
                                """.formatted(version(societyId, unitId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unitLabel").value("A-101-R"));
    }

    @Test
    void secretaryCanVacateDeactivateAndReactivateWhilePreservingOccupancyHistory() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "lifecycle-secretary-" + UUID.randomUUID();
        MembershipResponse secretaryPending = requestResident(societyId, secretaryUid, "L-SECRETARY");
        memberships.approve(societyId, secretaryPending.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        String residentUid = "lifecycle-resident-" + UUID.randomUUID();
        MembershipResponse residentPending = requestResident(societyId, residentUid, "L-101");
        MembershipResponse resident = memberships.approve(
                societyId, residentPending.membershipId(), Set.of(Role.OWNER), secretaryUid);
        int claimsSyncEventsBeforeVacating = claimsSyncEventCount(societyId, residentPending.membershipId());
        UUID unitId = units.list(societyId, 0, 50).items().stream()
                .filter(unit -> unit.unitLabel().equals("L-101"))
                .findFirst()
                .orElseThrow()
                .unitId();
        RequestPostProcessor secretary = secretaryToken(societyId, secretaryUid, secretaryPending.membershipId());

        mockMvc.perform(put("/api/v1/units/{unitId}/lifecycle", unitId)
                        .with(secretary)
                        .contentType("application/json")
                        .content(lifecycleBody("INACTIVE", societyId, unitId)))
                .andExpect(status().isConflict());
        mockMvc.perform(put("/api/v1/units/{unitId}/lifecycle", unitId)
                        .with(secretary)
                        .contentType("application/json")
                        .content(lifecycleBody("VACANT", societyId, unitId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lifecycleState").value("VACANT"));
        MembershipResponse suspendedResident = memberships.getMembership(societyId, residentPending.membershipId());
        assertThat(suspendedResident.status()).isEqualTo(MembershipStatus.SUSPENDED);
        assertThat(suspendedResident.authorizationVersion()).isEqualTo(resident.authorizationVersion() + 1);
        assertThat(claimsSyncEventCount(societyId, residentPending.membershipId()))
                .isEqualTo(claimsSyncEventsBeforeVacating + 1);
        assertThat(membershipAuthorization.hasCurrentApprovedMembership(
                        residentUid,
                        identityId(residentUid),
                        societyId,
                        resident.authorizationVersion()))
                .isFalse();
        mockMvc.perform(get("/api/v1/units/{unitId}/occupancy-history", unitId).with(secretary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].membershipId").value(residentPending.membershipId().toString()))
                .andExpect(jsonPath("$.items[0].endedAt").isNotEmpty());
        mockMvc.perform(put("/api/v1/units/{unitId}/lifecycle", unitId)
                        .with(secretary)
                        .contentType("application/json")
                        .content(lifecycleBody("INACTIVE", societyId, unitId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lifecycleState").value("INACTIVE"));
        mockMvc.perform(put("/api/v1/units/{unitId}/lifecycle", unitId)
                        .with(secretary)
                        .contentType("application/json")
                        .content(lifecycleBody("ACTIVE", societyId, unitId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lifecycleState").value("ACTIVE"));
    }

    @Test
    void vacatingUnitEndsOccupancyForMembershipAlreadySuspended() {
        UUID societyId = createSociety();
        String secretaryUid = "already-suspended-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "S-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse pending = requestResident(societyId, "already-suspended-resident-" + UUID.randomUUID(), "S-101");
        memberships.approve(societyId, pending.membershipId(), Set.of(Role.OWNER), secretaryUid);
        UUID unitId = units.list(societyId, 0, 50).items().stream()
                .filter(unit -> unit.unitLabel().equals("S-101"))
                .findFirst()
                .orElseThrow()
                .unitId();
        MembershipResponse suspended = memberships.setSuspended(societyId, pending.membershipId(), true);

        units.updateLifecycle(societyId, unitId, UnitLifecycleState.VACANT, version(societyId, unitId));

        MembershipResponse afterVacating = memberships.getMembership(societyId, pending.membershipId());
        assertThat(afterVacating.status()).isEqualTo(MembershipStatus.SUSPENDED);
        assertThat(afterVacating.authorizationVersion()).isEqualTo(suspended.authorizationVersion());
        assertThat(units.occupancyHistory(societyId, unitId, 0, 10).items())
                .singleElement()
                .satisfies(occupancy -> assertThat(occupancy.endedAt()).isNotNull());
    }

    @Test
    void cannotVacateTheOnlySecretaryUnitAndRollsBackTheChange() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "only-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "ONLY-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        UUID secretaryUnitId = units.list(societyId, 0, 50).items().getFirst().unitId();
        int claimsSyncEventsBeforeVacating = claimsSyncEventCount(societyId, secretary.membershipId());

        mockMvc.perform(put("/api/v1/units/{unitId}/lifecycle", secretaryUnitId)
                        .with(secretaryToken(societyId, secretaryUid, secretary.membershipId()))
                        .contentType("application/json")
                        .content(lifecycleBody("VACANT", societyId, secretaryUnitId)))
                .andExpect(status().isConflict())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));

        assertThat(units.list(societyId, 0, 50).items().getFirst().lifecycleState())
                .isEqualTo(UnitLifecycleState.ACTIVE);
        assertThat(memberships.getMembership(societyId, secretary.membershipId()).status())
                .isEqualTo(MembershipStatus.APPROVED);
        assertThat(units.occupancyHistory(societyId, secretaryUnitId, 0, 10).items())
                .singleElement()
                .satisfies(occupancy -> assertThat(occupancy.endedAt()).isNull());
        assertThat(claimsSyncEventCount(societyId, secretary.membershipId()))
                .isEqualTo(claimsSyncEventsBeforeVacating);
    }

    @Test
    void unitListingIsIsolatedToSecretaryTenant() throws Exception {
        UUID firstSociety = createSociety();
        UUID secondSociety = createSociety();
        String secretaryUid = "tenant-a-secretary-" + UUID.randomUUID();
        MembershipResponse pending = requestResident(firstSociety, secretaryUid, "TENANT-A");
        memberships.approve(firstSociety, pending.membershipId(), Set.of(Role.SECRETARY), "platform-admin");

        String otherUid = "tenant-b-resident-" + UUID.randomUUID();
        MembershipResponse otherPending = requestResident(secondSociety, otherUid, "TENANT-B-SECRET");
        memberships.approve(secondSociety, otherPending.membershipId(), Set.of(Role.OWNER), "second-secretary");
        UUID otherUnitId = units.list(secondSociety, 0, 50).items().getFirst().unitId();

        mockMvc.perform(get("/api/v1/units")
                        .with(secretaryToken(firstSociety, secretaryUid, pending.membershipId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].unitLabel").value("TENANT-A"))
                .andExpect(jsonPath("$.totalElements").value(1));
        mockMvc.perform(get("/api/v1/units/{unitId}/occupancy-history", otherUnitId)
                        .with(secretaryToken(firstSociety, secretaryUid, pending.membershipId())))
                .andExpect(status().isNotFound());
        mockMvc.perform(put("/api/v1/units/{unitId}/lifecycle", otherUnitId)
                        .with(secretaryToken(firstSociety, secretaryUid, pending.membershipId()))
                        .contentType("application/json")
                        .content(lifecycleBody("VACANT", firstSociety, otherUnitId)))
                .andExpect(status().isNotFound());
        assertThat(units.list(secondSociety, 0, 50).items().getFirst().lifecycleState())
                .isEqualTo(UnitLifecycleState.ACTIVE);
        assertThat(units.occupancyHistory(secondSociety, otherUnitId, 0, 10).items())
                .hasSize(1)
                .allSatisfy(occupancy -> assertThat(occupancy.endedAt()).isNull());
    }

    @Test
    void secretaryCannotUpdateUnitInAnotherSociety() throws Exception {
        UUID firstSociety = createSociety();
        UUID secondSociety = createSociety();

        String secretaryUid = "tenant-a-secretary-" + UUID.randomUUID();
        MembershipResponse secretaryPending = requestResident(firstSociety, secretaryUid, "TENANT-A");
        memberships.approve(firstSociety, secretaryPending.membershipId(), Set.of(Role.SECRETARY), "platform-admin");

        String residentUid = "tenant-b-resident-" + UUID.randomUUID();
        MembershipResponse residentPending = requestResident(secondSociety, residentUid, "TENANT-B");
        memberships.approve(secondSociety, residentPending.membershipId(), Set.of(Role.OWNER), "second-secretary");
        UnitResponse unitBeforeUpdate = units.list(secondSociety, 0, 50).items().getFirst();

        mockMvc.perform(put("/api/v1/units/{unitId}", unitBeforeUpdate.unitId())
                        .with(secretaryToken(firstSociety, secretaryUid, secretaryPending.membershipId()))
                        .contentType("application/json")
                        .content("""
                                {"unitLabel":"TENANT-B-HACKED","wing":"H","floorLabel":"9","carpetAreaSqft":999.00,"expectedVersion":%d}
                                """.formatted(version(firstSociety, unitBeforeUpdate.unitId()))))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND"));

        assertThat(units.list(secondSociety, 0, 50).items())
                .singleElement()
                .satisfies(unit -> {
                    assertThat(unit.unitId()).isEqualTo(unitBeforeUpdate.unitId());
                    assertThat(unit.unitLabel()).isEqualTo("TENANT-B");
                });
    }

    private RequestPostProcessor secretaryToken(UUID societyId, String firebaseUid, UUID membershipId) {
        UUID identityId = jdbc.queryForObject(
                "SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, firebaseUid);
        MembershipResponse membership = memberships.getMembership(societyId, membershipId);
        return jwt().jwt(token -> token
                        .subject(firebaseUid)
                        .claim("userId", identityId.toString())
                        .claim("tenantId", societyId.toString())
                        .claim("authorizationVersion", membership.authorizationVersion())
                        .claim("membershipAuthorizationVersion", membership.authorizationVersion())
                        .claim("roles", List.of(Role.SECRETARY.name())))
                .authorities(new SimpleGrantedAuthority(Role.SECRETARY.authority()));
    }

    private MembershipResponse requestResident(UUID societyId, String firebaseUid, String unitLabel) {
        return memberships.requestMembership(
                firebaseUid,
                "+919876543210",
                societyId,
                MembershipType.RESIDENT,
                new UnitApplicationRequest(
                        null,
                        new ProposedUnitDetails(unitLabel, null, null, null),
                        UnitRelationship.OWNER), "Test Member", null);
    }

    private int claimsSyncEventCount(UUID societyId, UUID membershipId) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbc.queryForObject(
                    """
                    SELECT count(*) FROM outbox
                    WHERE tenant_id = ? AND event_type = 'platform.membership.claims.sync'
                      AND payload ->> 'membershipId' = ?
                    """,
                    Integer.class,
                    societyId,
                    membershipId.toString());
        });
    }

    private String lifecycleBody(String state, UUID societyId, UUID unitId) {
        return "{\"lifecycleState\":\"" + state + "\",\"expectedVersion\":" + version(societyId, unitId) + "}";
    }

    private long version(UUID societyId, UUID unitId) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbc.queryForList("SELECT version FROM society_unit WHERE id = ?", Long.class, unitId)
                    .stream().findFirst().orElse(0L);
        });
    }

    private UUID createSociety() {
        return societies.onboard(new CreateSocietyRequest(
                        "Unit Administration Test " + UUID.randomUUID(), "1 Test Road", "MH"))
                .getId();
    }

    private UUID identityId(String firebaseUid) {
        return jdbc.queryForObject("SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, firebaseUid);
    }
}
