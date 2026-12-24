package com.societix.platform.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
    void twoBlocksCanEachHoldUnit101AndASocietyWithoutBlocksStillWorks() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "blocks-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "SECRETARY-FLAT");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());
        UUID towerB = blockId(mockMvc.perform(post("/api/v1/blocks").with(token).contentType("application/json")
                        .content("{\"name\":\"Tower B\",\"kind\":\"TOWER\",\"sortOrder\":2}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("TOWER"))
                .andReturn().getResponse().getContentAsString());
        UUID towerA = blockId(mockMvc.perform(post("/api/v1/blocks").with(token).contentType("application/json")
                        .content("{\"name\":\"Tower A\",\"kind\":\"TOWER\",\"sortOrder\":1}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        mockMvc.perform(post("/api/v1/blocks").with(token).contentType("application/json")
                        .content("{\"name\":\"Tower A\",\"kind\":\"WING\"}"))
                .andExpect(status().isConflict());

        for (String label : List.of("A-101", "B-101", "V-101", "V-102")) {
            memberships.approve(societyId,
                    requestTenant(societyId, "blocks-" + label + "-" + UUID.randomUUID(), label).membershipId(),
                    Set.of(Role.TENANT), secretaryUid);
        }
        renameUnit(token, societyId, unitIdByLabel(societyId, "A-101"), "101", towerA).andExpect(status().isOk());
        renameUnit(token, societyId, unitIdByLabel(societyId, "B-101"), "101", towerB).andExpect(status().isOk());
        renameUnit(token, societyId, unitIdByLabel(societyId, "V-101"), "101", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blockId").isEmpty());
        renameUnit(token, societyId, unitIdByLabel(societyId, "V-102"), "101", null)
                .andExpect(status().isConflict());

        mockMvc.perform(get("/api/v1/blocks").with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].name").value("Tower A"))
                .andExpect(jsonPath("$.items[1].name").value("Tower B"));
        mockMvc.perform(get("/api/v1/blocks/{blockId}/units", towerB).with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].unitLabel").value("101"))
                .andExpect(jsonPath("$.items[0].blockName").value("Tower B"));
        mockMvc.perform(get("/api/v1/units?size=100").with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[-2].blockName").value("Tower A"))
                .andExpect(jsonPath("$.items[-1].blockName").value("Tower B"));

        UUID otherSociety = createSociety();
        String otherUid = "blocks-other-secretary-" + UUID.randomUUID();
        MembershipResponse otherSecretary = requestResident(otherSociety, otherUid, "OTHER-FLAT");
        memberships.approve(otherSociety, otherSecretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        RequestPostProcessor outsider = secretaryToken(otherSociety, otherUid, otherSecretary.membershipId());
        mockMvc.perform(get("/api/v1/blocks/{blockId}/units", towerB).with(outsider))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/blocks").with(outsider))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    /** A proposed unit goes into a block only by its blockId; a wing name is never matched to a block. */
    @Test
    void aProposedUnitIsPlacedInABlockOnlyByItsBlockId() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "proposed-block-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "SECRETARY-FLAT");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());
        UUID towerA = blockId(mockMvc.perform(post("/api/v1/blocks").with(token).contentType("application/json")
                        .content("{\"name\":\"Tower A\",\"kind\":\"TOWER\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());

        MembershipResponse inTowerA = propose(societyId, new ProposedUnitDetails("101", "Tower A", "1", null, towerA));
        memberships.approve(societyId, inTowerA.membershipId(), Set.of(Role.TENANT), secretaryUid);
        assertThat(blockOf(societyId, "101")).isEqualTo(towerA);

        // A mistyped wing with no blockId is refused instead of creating a unit outside every block.
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> propose(societyId, new ProposedUnitDetails("102", "Towr A", "1", null)))
                .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                        refused -> assertThat(refused.getStatusCode().value()).isEqualTo(400));
        // Another society's block is not found here.
        UUID otherSociety = createSociety();
        String otherUid = "proposed-block-other-" + UUID.randomUUID();
        MembershipResponse otherSecretary = requestResident(otherSociety, otherUid, "OTHER-FLAT");
        memberships.approve(otherSociety, otherSecretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        UUID foreignBlock = blockId(mockMvc.perform(post("/api/v1/blocks")
                        .with(secretaryToken(otherSociety, otherUid, otherSecretary.membershipId()))
                        .contentType("application/json")
                        .content("{\"name\":\"Tower A\",\"kind\":\"TOWER\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> propose(societyId, new ProposedUnitDetails("103", null, "1", null, foreignBlock)))
                .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                        refused -> assertThat(refused.getStatusCode().value()).isEqualTo(400));

        // With neither a block nor a wing the unit stays outside every block, as a villa would.
        MembershipResponse villa = propose(societyId, new ProposedUnitDetails("V-1", null, null, null));
        memberships.approve(societyId, villa.membershipId(), Set.of(Role.TENANT), secretaryUid);
        assertThat(blockOf(societyId, "V-1")).isNull();

        // An older pending application whose wing matched no block is not approved into a block-less unit.
        MembershipResponse legacy = propose(societyId, new ProposedUnitDetails("104", null, "1", null));
        transactions.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            jdbc.update("UPDATE unit_application SET proposed_wing = 'Tower Q' WHERE membership_id = ?",
                    legacy.membershipId());
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> memberships.approve(
                        societyId, legacy.membershipId(), Set.of(Role.TENANT), secretaryUid))
                .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                        refused -> assertThat(refused.getStatusCode().value()).isEqualTo(409));
        assertThat(blockOf(societyId, "104")).as("no unit was created").isNull();
    }

    private MembershipResponse propose(UUID societyId, ProposedUnitDetails unit) {
        return memberships.requestMembership(
                "proposed-block-" + UUID.randomUUID(),
                "+919876543210",
                societyId,
                MembershipType.RESIDENT,
                new UnitApplicationRequest(null, unit, UnitRelationship.TENANT));
    }

    private UUID blockOf(UUID societyId, String label) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbc.queryForList("SELECT block_id FROM society_unit WHERE unit_label = ?", UUID.class, label)
                    .stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
        });
    }

    @Test
    void aRenamedUnitKeepsItsEarlierLabelAndStoresBillingAttributesAndMeters() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "attributes-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "ATTR-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse tenant = requestTenant(societyId, "attributes-tenant-" + UUID.randomUUID(), "B-1204");
        memberships.approve(societyId, tenant.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID unitId = unitIdByLabel(societyId, "B-1204");
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());

        mockMvc.perform(put("/api/v1/units/{unitId}", unitId).with(token).contentType("application/json")
                        .content("""
                                {"unitLabel":"B-1204A","floorLabel":"12","carpetAreaSqft":980.00,
                                 "unitType":"APARTMENT","superBuiltupAreaSqft":1250.50,"bedrooms":3,
                                 "intercomExtension":"1204","billingAddress":"Flat B-1204A, Lake Road, Pune",
                                 "expectedVersion":%d}
                                """.formatted(version(societyId, unitId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unitType").value("APARTMENT"))
                .andExpect(jsonPath("$.superBuiltupAreaSqft").value(1250.50))
                .andExpect(jsonPath("$.bedrooms").value(3))
                .andExpect(jsonPath("$.intercomExtension").value("1204"))
                .andExpect(jsonPath("$.billingAddress").value("Flat B-1204A, Lake Road, Pune"));
        mockMvc.perform(get("/api/v1/units/{unitId}/label-history", unitId).with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].unitLabel").value("B-1204"));

        mockMvc.perform(post("/api/v1/units/{unitId}/meters", unitId).with(token).contentType("application/json")
                        .content("{\"meterKind\":\"WATER\",\"meterNumber\":\"W-88231\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].meterKind").value("WATER"));
        mockMvc.perform(post("/api/v1/units/{unitId}/meters", unitId).with(token).contentType("application/json")
                        .content("{\"meterKind\":\"WATER\",\"meterNumber\":\"W-88231\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(put("/api/v1/units/{unitId}", unitId).with(token).contentType("application/json")
                        .content("{\"unitLabel\":\"X\",\"bedrooms\":21,\"expectedVersion\":0}"))
                .andExpect(status().isBadRequest());
    }

    private org.springframework.test.web.servlet.ResultActions renameUnit(
            RequestPostProcessor token, UUID societyId, UUID unitId, String label, UUID blockId) throws Exception {
        return mockMvc.perform(put("/api/v1/units/{unitId}", unitId).with(token).contentType("application/json")
                .content("{\"unitLabel\":\"" + label + "\",\"blockId\":" + (blockId == null ? "null" : "\"" + blockId + "\"")
                        + ",\"expectedVersion\":" + version(societyId, unitId) + "}"));
    }

    private static UUID blockId(String json) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\"blockId\":\"([0-9a-f-]+)\"").matcher(json);
        if (!matcher.find()) {
            throw new IllegalStateException("No blockId in " + json);
        }
        return UUID.fromString(matcher.group(1));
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

    private MembershipResponse requestTenant(UUID societyId, String firebaseUid, String unitLabel) {
        return memberships.requestMembership(
                firebaseUid,
                "+919876543210",
                societyId,
                MembershipType.RESIDENT,
                new UnitApplicationRequest(
                        null,
                        new ProposedUnitDetails(unitLabel, null, null, null),
                        UnitRelationship.TENANT));
    }

    private UUID unitIdByLabel(UUID societyId, String label) {
        return units.list(societyId, 0, 100).items().stream()
                .filter(unit -> unit.unitLabel().equals(label))
                .findFirst()
                .orElseThrow()
                .unitId();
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
                        UnitRelationship.OWNER));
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
