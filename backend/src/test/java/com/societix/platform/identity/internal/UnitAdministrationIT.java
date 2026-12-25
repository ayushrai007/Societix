package com.societix.platform.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.TestcontainersConfiguration;
import com.societix.platform.identity.api.HouseholdMemberRequest;
import com.societix.platform.identity.api.MembershipResponse;
import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.api.UnitOwnerResponse;
import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.ResidenceRelationship;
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
import org.springframework.web.server.ResponseStatusException;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

// These tests drive claims sync themselves; the outbox poller would call the shared claims mock on its own thread.
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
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
        // A tenant: vacating ends their only relationship, so they are suspended (SOC-17).
        MembershipResponse residentPending = requestTenant(societyId, residentUid, "L-101");
        MembershipResponse resident = memberships.approve(
                societyId, residentPending.membershipId(), Set.of(Role.TENANT), secretaryUid);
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
                new UnitApplicationRequest(null, unit, UnitRelationship.TENANT),
                "Test Member",
                null);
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
    void vacatingEndsResidenceButOwnersKeepOwnershipAndMembership() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "owner-vacate-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "OV-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse owner = requestResident(societyId, "owner-vacate-" + UUID.randomUUID(), "OV-101");
        memberships.approve(societyId, owner.membershipId(), Set.of(Role.OWNER), secretaryUid);
        UUID unitId = unitIdByLabel(societyId, "OV-101");
        MembershipResponse tenant = requestForUnit(
                societyId, "owner-vacate-tenant-" + UUID.randomUUID(), unitId, UnitRelationship.TENANT);
        memberships.approve(societyId, tenant.membershipId(), Set.of(Role.TENANT), secretaryUid);
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());

        mockMvc.perform(put("/api/v1/units/{unitId}/lifecycle", unitId)
                        .with(token)
                        .contentType("application/json")
                        .content(lifecycleBody("VACANT", societyId, unitId)))
                .andExpect(status().isOk());

        assertThat(memberships.getMembership(societyId, owner.membershipId()).status())
                .isEqualTo(MembershipStatus.APPROVED);
        assertThat(memberships.getMembership(societyId, tenant.membershipId()).status())
                .isEqualTo(MembershipStatus.SUSPENDED);
        mockMvc.perform(get("/api/v1/units/{unitId}/owners", unitId).with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].membershipId").value(owner.membershipId().toString()))
                .andExpect(jsonPath("$.items[0].shareBasisPoints").value(10000));
        mockMvc.perform(get("/api/v1/units/{unitId}/residents", unitId).with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        assertThat(units.occupancyHistory(societyId, unitId, 0, 10).items())
                .hasSize(2)
                .allSatisfy(stay -> {
                    assertThat(stay.endedAt()).isNotNull();
                    assertThat(stay.movedOutOn()).isNotNull().isAfterOrEqualTo(stay.movedInOn());
                });
    }

    @Test
    void aTenantWhoStillLivesElsewhereIsNotSuspended() {
        UUID societyId = createSociety();
        String secretaryUid = "two-homes-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "TH-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse tenant = requestTenant(societyId, "two-homes-tenant-" + UUID.randomUUID(), "TH-101");
        memberships.approve(societyId, tenant.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID firstUnit = unitIdByLabel(societyId, "TH-101");
        UUID secondUnit = unitIdByLabel(societyId, "TH-SECRETARY");
        units.addHouseholdMember(societyId, secondUnit,
                new HouseholdMemberRequest(tenant.membershipId(), ResidenceRelationship.CARETAKER, null), secretaryUid);

        units.updateLifecycle(societyId, firstUnit, UnitLifecycleState.VACANT, version(societyId, firstUnit));

        assertThat(memberships.getMembership(societyId, tenant.membershipId()).status())
                .isEqualTo(MembershipStatus.APPROVED);
        assertThat(units.residents(societyId, secondUnit))
                .anySatisfy(resident -> assertThat(resident.relationship()).isEqualTo(ResidenceRelationship.CARETAKER));
    }

    @Test
    void aScheduledOwnerWhoMovesOutBeforeTheOwnershipStartsKeepsTheirMembership() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "scheduled-owner-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "SO-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse tenant = requestTenant(societyId, "scheduled-owner-" + UUID.randomUUID(), "SO-101");
        memberships.approve(societyId, tenant.membershipId(), Set.of(Role.TENANT), secretaryUid);
        MembershipResponse renter = requestTenant(societyId, "scheduled-owner-renter-" + UUID.randomUUID(), "SO-102");
        memberships.approve(societyId, renter.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID currentHome = unitIdByLabel(societyId, "SO-101");
        // A rented flat with no recorded owner, which the tenant buys from tomorrow.
        UUID boughtUnit = unitIdByLabel(societyId, "SO-102");
        java.time.LocalDate tomorrow = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).plusDays(1);
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());

        mockMvc.perform(post("/api/v1/units/{unitId}/owners", boughtUnit)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + tenant.membershipId()
                                + "\",\"shareBasisPoints\":10000,\"startsOn\":\"" + tomorrow + "\"}"))
                .andExpect(status().isOk());
        units.updateLifecycle(societyId, currentHome, UnitLifecycleState.VACANT, version(societyId, currentHome));

        // The member's last stay ended today, but their ownership of the bought unit starts tomorrow.
        assertThat(memberships.getMembership(societyId, tenant.membershipId()).status())
                .isEqualTo(MembershipStatus.APPROVED);
        assertThat(units.owners(societyId, boughtUnit).items())
                .anySatisfy(owner -> {
                    assertThat(owner.membershipId()).isEqualTo(tenant.membershipId());
                    assertThat(owner.startsOn()).isEqualTo(tomorrow);
                });
    }

    @Test
    void anOwnerCanHoldTwoUnitsAndCoOwnersShareAtMostTheWhole() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "co-owner-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "CO-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse owner = requestResident(societyId, "co-owner-a-" + UUID.randomUUID(), "CO-101");
        memberships.approve(societyId, owner.membershipId(), Set.of(Role.OWNER), secretaryUid);
        MembershipResponse other = requestTenant(societyId, "co-owner-b-" + UUID.randomUUID(), "CO-102");
        memberships.approve(societyId, other.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID secondUnit = unitIdByLabel(societyId, "CO-102");
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());

        mockMvc.perform(post("/api/v1/units/{unitId}/owners", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + owner.membershipId() + "\",\"shareBasisPoints\":6000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].shareBasisPoints").value(6000));
        // Approving a co-owner never changes the existing shares: the new owner's share is unknown
        // until the Secretary records the allocation.
        MembershipResponse coOwner = requestForUnit(
                societyId, "co-owner-c-" + UUID.randomUUID(), secondUnit, UnitRelationship.OWNER);
        memberships.approve(societyId, coOwner.membershipId(), Set.of(Role.OWNER), secretaryUid);
        assertThat(units.owners(societyId, secondUnit).items())
                .extracting(UnitOwnerResponse::shareBasisPoints)
                .containsExactlyInAnyOrder(6000, null);
        assertThat(units.owners(societyId, unitIdByLabel(societyId, "CO-101")).items())
                .singleElement()
                .satisfies(own -> assertThat(own.membershipId()).isEqualTo(owner.membershipId()));
        mockMvc.perform(post("/api/v1/units/{unitId}/owners", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + other.membershipId() + "\",\"shareBasisPoints\":1}"))
                .andExpect(status().isConflict());

        String today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).toString();
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, secondUnit, today, owner.membershipId(), 6000, coOwner.membershipId(), 4000)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2));
        assertThat(units.owners(societyId, secondUnit).items())
                .extracting(UnitOwnerResponse::shareBasisPoints)
                .containsExactlyInAnyOrder(6000, 4000);
        mockMvc.perform(post("/api/v1/units/{unitId}/owners", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + other.membershipId() + "\",\"shareBasisPoints\":1}"))
                .andExpect(status().isConflict());

        MembershipResponse thirdOwner = requestForUnit(
                societyId, "co-owner-d-" + UUID.randomUUID(), secondUnit, UnitRelationship.OWNER);
        memberships.approve(societyId, thirdOwner.membershipId(), Set.of(Role.OWNER), secretaryUid);
        assertThat(units.owners(societyId, secondUnit).items())
                .extracting(UnitOwnerResponse::shareBasisPoints)
                .containsExactlyInAnyOrder(6000, 4000, null);
        assertThat(endedOwnerships(societyId, secondUnit)).as("approval ends no share").isEqualTo(2);

        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, secondUnit, today, owner.membershipId(), 6000, coOwner.membershipId(), 4000)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The shares must name exactly the unit's current owners"));
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, secondUnit, today, owner.membershipId(), 6000, coOwner.membershipId(), 3000,
                                thirdOwner.membershipId(), 2000)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, secondUnit, today, owner.membershipId(), 3000, owner.membershipId(), 3000,
                                thirdOwner.membershipId(), 2000)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, secondUnit, "2020-01-01", owner.membershipId(), 5000, coOwner.membershipId(), 3000,
                                thirdOwner.membershipId(), 2000)))
                .andExpect(status().isConflict());
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, secondUnit, today, owner.membershipId(), 5000, coOwner.membershipId(), 3000,
                                thirdOwner.membershipId(), 2000)))
                .andExpect(status().isOk());
        assertThat(units.owners(societyId, secondUnit).items())
                .extracting(UnitOwnerResponse::membershipId, UnitOwnerResponse::shareBasisPoints)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(owner.membershipId(), 5000),
                        org.assertj.core.groups.Tuple.tuple(coOwner.membershipId(), 3000),
                        org.assertj.core.groups.Tuple.tuple(thirdOwner.membershipId(), 2000));
        assertThat(endedOwnerships(societyId, secondUnit)).isEqualTo(5);

        // A retry of the same allocation changes nothing and adds no history.
        Integer rowsBeforeRetry = ownershipRows(societyId, secondUnit);
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, secondUnit, today, owner.membershipId(), 5000, coOwner.membershipId(), 3000,
                                thirdOwner.membershipId(), 2000)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3));
        assertThat(ownershipRows(societyId, secondUnit)).isEqualTo(rowsBeforeRetry);

        // A later allocation of half the unit leaves today's 10000 in force until it starts. Nothing may
        // start under it, and from its date the other half is free.
        String later = java.time.LocalDate.parse(today).plusDays(30).toString();
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, secondUnit, later, owner.membershipId(), 2500, coOwner.membershipId(), 1500,
                                thirdOwner.membershipId(), 1000)))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/units/{unitId}/owners", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + other.membershipId() + "\",\"shareBasisPoints\":5000}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(
                        "The ownership change cannot start before the unit's latest ownership change on " + later));
        mockMvc.perform(post("/api/v1/units/{unitId}/owners", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + other.membershipId() + "\",\"shareBasisPoints\":5000,"
                                + "\"startsOn\":\"" + later + "\"}"))
                .andExpect(status().isOk());
        // The database holds the same rule for any row and date range, whatever writes it.
        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
                    jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
                    jdbc.update("INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, "
                                    + "starts_on, ends_on) VALUES (gen_random_uuid(), ?, ?, ?, 1000, ?::date, ?::date)",
                            societyId, secondUnit, secretary.membershipId(), today,
                            java.time.LocalDate.parse(today).plusDays(10).toString());
                }))
                .hasMessageContaining("above 10000");

        // An older allocation sent again after a newer one is refused, not applied (SOC-50).
        long seen = units.owners(societyId, secondUnit).version();
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(sharesAt(seen, later, owner.membershipId(), 3000, coOwner.membershipId(), 1000,
                                thirdOwner.membershipId(), 1000, other.membershipId(), 5000)))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", secondUnit)
                        .with(token)
                        .contentType("application/json")
                        .content(sharesAt(seen, later, owner.membershipId(), 2500, coOwner.membershipId(), 1500,
                                thirdOwner.membershipId(), 1000, other.membershipId(), 5000)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        // Today's allocation stays listed until the later one starts; the replaced plan for that date,
        // which never took effect, is not.
        assertThat(units.owners(societyId, secondUnit).items())
                .filteredOn(item -> item.endsOn() != null)
                .extracting(UnitOwnerResponse::shareBasisPoints, UnitOwnerResponse::endsOn)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(5000, java.time.LocalDate.parse(later)),
                        org.assertj.core.groups.Tuple.tuple(3000, java.time.LocalDate.parse(later)),
                        org.assertj.core.groups.Tuple.tuple(2000, java.time.LocalDate.parse(later)));
        assertThat(units.owners(societyId, secondUnit).items())
                .filteredOn(item -> item.endsOn() == null)
                .extracting(UnitOwnerResponse::membershipId, UnitOwnerResponse::shareBasisPoints)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(owner.membershipId(), 3000),
                        org.assertj.core.groups.Tuple.tuple(coOwner.membershipId(), 1000),
                        org.assertj.core.groups.Tuple.tuple(thirdOwner.membershipId(), 1000),
                        org.assertj.core.groups.Tuple.tuple(other.membershipId(), 5000));
    }

    @Test
    void ownersAndTheirVersionComeFromOneSnapshot() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "snapshot-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "SN-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse owner = requestResident(societyId, "snapshot-owner-" + UUID.randomUUID(), "SN-101");
        memberships.approve(societyId, owner.membershipId(), Set.of(Role.OWNER), secretaryUid);
        UUID unit = unitIdByLabel(societyId, "SN-101");
        MembershipResponse coOwner = requestForUnit(
                societyId, "snapshot-co-owner-" + UUID.randomUUID(), unit, UnitRelationship.OWNER);
        memberships.approve(societyId, coOwner.membershipId(), Set.of(Role.OWNER), secretaryUid);
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
        java.util.function.IntFunction<com.societix.platform.identity.api.OwnershipSharesRequest> allocation =
                first -> new com.societix.platform.identity.api.OwnershipSharesRequest(today, List.of(
                        new com.societix.platform.identity.api.OwnershipSharesRequest.Share(owner.membershipId(), first),
                        new com.societix.platform.identity.api.OwnershipSharesRequest.Share(
                                coOwner.membershipId(), 10000 - first)),
                        units.owners(societyId, unit).version());
        units.setOwnershipShares(societyId, unit, allocation.apply(6000));
        long start = units.owners(societyId, unit).version();

        // Each change adds two rows, alternating 6000/4000 and 4000/6000, so every version names one
        // allocation. A read that paired shares with another change's version would show the other split.
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var writing = new java.util.concurrent.atomic.AtomicBoolean(true);
        try {
            var writer = executor.submit(() -> {
                try {
                    for (int change = 1; change <= 60; change++) {
                        units.setOwnershipShares(societyId, unit, allocation.apply(change % 2 == 1 ? 4000 : 6000));
                    }
                } finally {
                    writing.set(false);
                }
                return null;
            });
            var reader = executor.submit(() -> {
                int reads = 0;
                while (writing.get() || reads == 0) {
                    var read = units.owners(societyId, unit);
                    long changes = (read.version() - start) / 2;
                    int expected = changes % 2 == 0 ? 6000 : 4000;
                    assertThat(read.items())
                            .filteredOn(item -> item.membershipId().equals(owner.membershipId()))
                            .singleElement()
                            .satisfies(item -> assertThat(item.shareBasisPoints())
                                    .as("shares read with version %d", read.version()).isEqualTo(expected));
                    reads++;
                }
                return reads;
            });
            writer.get(60, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(reader.get(60, java.util.concurrent.TimeUnit.SECONDS)).isPositive();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void vacatingTwoUnitsAtOnceStillSuspendsAMemberLeftWithNone() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "two-vacates-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "TV-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse tenant = requestTenant(societyId, "two-vacates-tenant-" + UUID.randomUUID(), "TV-101");
        memberships.approve(societyId, tenant.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID firstUnit = unitIdByLabel(societyId, "TV-101");
        MembershipResponse neighbour = requestTenant(societyId, "two-vacates-other-" + UUID.randomUUID(), "TV-102");
        memberships.approve(societyId, neighbour.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID secondUnit = unitIdByLabel(societyId, "TV-102");
        units.addHouseholdMember(societyId, secondUnit,
                new HouseholdMemberRequest(tenant.membershipId(), ResidenceRelationship.CARETAKER, null), secretaryUid);
        long firstVersion = version(societyId, firstUnit);
        long secondVersion = version(societyId, secondUnit);

        // The first vacate holds its transaction open while the second runs. Each would otherwise see
        // the other unit's stay as still current and leave the member approved with no unit at all.
        var firstDone = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> transactions.executeWithoutResult(status -> {
                units.updateLifecycle(societyId, firstUnit, UnitLifecycleState.VACANT, firstVersion);
                firstDone.countDown();
                try {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(firstDone.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(() ->
                    units.updateLifecycle(societyId, secondUnit, UnitLifecycleState.VACANT, secondVersion));
            Thread.sleep(500);
            release.countDown();
            first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            second.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        assertThat(memberships.getMembership(societyId, tenant.membershipId()).status())
                .isEqualTo(MembershipStatus.SUSPENDED);
    }

    @Test
    void aStayCannotStartInTheFuture() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "future-stay-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "FS-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse tenant = requestTenant(societyId, "future-stay-tenant-" + UUID.randomUUID(), "FS-101");
        memberships.approve(societyId, tenant.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID secretaryUnit = unitIdByLabel(societyId, "FS-SECRETARY");
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());
        String later = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).plusDays(30).toString();

        mockMvc.perform(post("/api/v1/units/{unitId}/household-members", secretaryUnit)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + tenant.membershipId()
                                + "\",\"relationship\":\"CARETAKER\",\"movedInOn\":\"" + later + "\"}"))
                .andExpect(status().isBadRequest());
        assertThat(units.residents(societyId, secretaryUnit))
                .noneSatisfy(resident -> assertThat(resident.membershipId()).isEqualTo(tenant.membershipId()));
    }

    @Test
    void twoTransactionsCannotTogetherAllocateMoreThanTheWholeUnit() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "race-shares-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "RS-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse renter = requestTenant(societyId, "race-shares-renter-" + UUID.randomUUID(), "RS-101");
        memberships.approve(societyId, renter.membershipId(), Set.of(Role.TENANT), secretaryUid);
        MembershipResponse buyer = requestTenant(societyId, "race-shares-buyer-" + UUID.randomUUID(), "RS-102");
        memberships.approve(societyId, buyer.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID unit = unitIdByLabel(societyId, "RS-101");

        // Each transaction alone stays within 10000; together they would record 12000. The first holds
        // its insert open, so the second can only pass if the check ignores the uncommitted row.
        var firstInserted = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> transactions.executeWithoutResult(status -> {
                insertShare(societyId, unit, renter.membershipId(), 6000);
                firstInserted.countDown();
                try {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(firstInserted.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(() -> transactions.executeWithoutResult(
                    status -> insertShare(societyId, unit, buyer.membershipId(), 6000)));
            Thread.sleep(500);
            assertThat(second.isDone()).as("the second check waits for the first transaction").isFalse();
            release.countDown();
            first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThatThrownBy(() -> second.get(10, java.util.concurrent.TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(java.sql.SQLException.class)
                    .rootCause()
                    .extracting(cause -> ((java.sql.SQLException) cause).getSQLState())
                    .isEqualTo("23514");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        assertThat(ownershipRows(societyId, unit)).isEqualTo(1);
    }

    @Test
    void aScheduledShareChangeLeavesTodaysOwnersInEffectUntilItsDate() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "scheduled-shares-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "SS-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse first = requestTenant(societyId, "scheduled-shares-a-" + UUID.randomUUID(), "SS-101");
        memberships.approve(societyId, first.membershipId(), Set.of(Role.TENANT), secretaryUid);
        MembershipResponse second = requestTenant(societyId, "scheduled-shares-b-" + UUID.randomUUID(), "SS-102");
        memberships.approve(societyId, second.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID unit = unitIdByLabel(societyId, "SS-101");
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
        java.time.LocalDate changeOn = today.plusDays(10);
        for (Object[] owner : new Object[][] {{first.membershipId(), 6000}, {second.membershipId(), 4000}}) {
            mockMvc.perform(post("/api/v1/units/{unitId}/owners", unit)
                            .with(token)
                            .contentType("application/json")
                            .content("{\"membershipId\":\"" + owner[0] + "\",\"shareBasisPoints\":" + owner[1] + "}"))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(put("/api/v1/units/{unitId}/owners/shares", unit)
                        .with(token)
                        .contentType("application/json")
                        .content(shares(societyId, unit, changeOn.toString(),
                                first.membershipId(), 5000, second.membershipId(), 5000)))
                .andExpect(status().isOk());

        // Until the change starts, today's 60/40 split stays in effect and is listed with its end date,
        // next to the 50/50 split that follows it.
        List<UnitOwnerResponse> owners = units.owners(societyId, unit).items();
        assertThat(owners).hasSize(4);
        assertThat(owners)
                .filteredOn(owner -> !owner.startsOn().isAfter(today))
                .extracting(UnitOwnerResponse::membershipId, UnitOwnerResponse::shareBasisPoints, UnitOwnerResponse::endsOn)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(first.membershipId(), 6000, changeOn),
                        org.assertj.core.groups.Tuple.tuple(second.membershipId(), 4000, changeOn));
        assertThat(owners)
                .filteredOn(owner -> owner.startsOn().equals(changeOn))
                .extracting(UnitOwnerResponse::shareBasisPoints, UnitOwnerResponse::endsOn)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(5000, null), org.assertj.core.groups.Tuple.tuple(5000, null));
        mockMvc.perform(get("/api/v1/units/{unitId}/owners", unit).with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(4))
                .andExpect(jsonPath("$.items[0].endsOn").value(changeOn.toString()))
                .andExpect(jsonPath("$.items[0].origin").value("RECORDED"))
                .andExpect(jsonPath("$.items[0].verified").value(true));

        // Each owner still holds a relationship with the unit today, so vacating their homes keeps them.
        units.updateLifecycle(societyId, unitIdByLabel(societyId, "SS-102"), UnitLifecycleState.VACANT,
                version(societyId, unitIdByLabel(societyId, "SS-102")));
        assertThat(memberships.getMembership(societyId, second.membershipId()).status())
                .isEqualTo(MembershipStatus.APPROVED);
    }

    @Test
    void ownershipInferredFromOldResidenceRecordsIsMarkedAsSuch() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "legacy-owner-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "LO-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse member = requestTenant(societyId, "legacy-owner-" + UUID.randomUUID(), "LO-101");
        memberships.approve(societyId, member.membershipId(), Set.of(Role.TENANT), secretaryUid);
        UUID unit = unitIdByLabel(societyId, "LO-101");
        // The shape V27 back-fills: the owner's stay dates, origin LEGACY_RESIDENCE.
        transactions.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            jdbc.update("INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, "
                            + "starts_on, origin) VALUES (?, ?, ?, ?, 10000, DATE '2024-01-01', 'LEGACY_RESIDENCE')",
                    UUID.randomUUID(), societyId, unit, member.membershipId());
        });

        mockMvc.perform(get("/api/v1/units/{unitId}/owners", unit)
                        .with(secretaryToken(societyId, secretaryUid, secretary.membershipId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].membershipId").value(member.membershipId().toString()))
                .andExpect(jsonPath("$.items[0].origin").value("LEGACY_RESIDENCE"))
                .andExpect(jsonPath("$.items[0].startsOn").value("2024-01-01"))
                .andExpect(jsonPath("$.items[0].verified").value(false));

        // The Secretary confirms it: dates and share are kept, and it becomes verified. Again is harmless.
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());
        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(post("/api/v1/units/{unitId}/owners/{membershipId}/confirmation", unit, member.membershipId())
                            .with(token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].origin").value("LEGACY_RESIDENCE"))
                    .andExpect(jsonPath("$.items[0].startsOn").value("2024-01-01"))
                    .andExpect(jsonPath("$.items[0].shareBasisPoints").value(10000))
                    .andExpect(jsonPath("$.items[0].verified").value(true));
        }
        // Only an owner of the unit can be confirmed.
        mockMvc.perform(post("/api/v1/units/{unitId}/owners/{membershipId}/confirmation", unit, secretary.membershipId())
                        .with(token))
                .andExpect(status().isNotFound());
    }

    private void insertShare(UUID societyId, UUID unit, UUID membershipId, int share) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
        jdbc.update("INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, starts_on) "
                        + "VALUES (?, ?, ?, ?, ?, DATE '2026-01-01')",
                UUID.randomUUID(), societyId, unit, membershipId, share);
    }

    private Integer ownershipRows(UUID societyId, UUID unitId) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbc.queryForObject("SELECT count(*) FROM unit_ownership WHERE unit_id = ?", Integer.class, unitId);
        });
    }

    private Integer endedOwnerships(UUID societyId, UUID unitId) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbc.queryForObject(
                    "SELECT count(*) FROM unit_ownership WHERE unit_id = ? AND ends_on IS NOT NULL", Integer.class, unitId);
        });
    }

    /** A shares body that sends the allocation's current version as expectedVersion. */
    private String shares(UUID societyId, UUID unitId, String effectiveFrom, Object... membersAndShares) {
        return sharesAt(units.owners(societyId, unitId).version(), effectiveFrom, membersAndShares);
    }

    private static String sharesAt(long expectedVersion, String effectiveFrom, Object... membersAndShares) {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < membersAndShares.length; i += 2) {
            items.append(i == 0 ? "" : ",").append("{\"membershipId\":\"").append(membersAndShares[i])
                    .append("\",\"shareBasisPoints\":").append(membersAndShares[i + 1]).append('}');
        }
        return "{\"effectiveFrom\":\"" + effectiveFrom + "\",\"expectedVersion\":" + expectedVersion
                + ",\"shares\":[" + items + "]}";
    }

    @Test
    void householdMembersJoinAnExistingUnitAndOwnershipEndpointsAreTenantIsolated() throws Exception {
        UUID societyId = createSociety();
        String secretaryUid = "household-secretary-" + UUID.randomUUID();
        MembershipResponse secretary = requestResident(societyId, secretaryUid, "HH-SECRETARY");
        memberships.approve(societyId, secretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        MembershipResponse owner = requestResident(societyId, "household-owner-" + UUID.randomUUID(), "HH-101");
        memberships.approve(societyId, owner.membershipId(), Set.of(Role.OWNER), secretaryUid);
        UUID unitId = unitIdByLabel(societyId, "HH-101");

        assertThatThrownBy(() -> memberships.requestMembership(
                        "household-proposal-" + UUID.randomUUID(), "+919876543210", societyId, MembershipType.RESIDENT,
                        new UnitApplicationRequest(null, new ProposedUnitDetails("HH-NEW", null, null, null),
                                UnitRelationship.FAMILY), "Test Member", null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("existing unit");
        MembershipResponse family = requestForUnit(
                societyId, "household-family-" + UUID.randomUUID(), unitId, UnitRelationship.FAMILY);
        assertThat(family.status()).isEqualTo(MembershipStatus.PENDING);
        RequestPostProcessor token = secretaryToken(societyId, secretaryUid, secretary.membershipId());
        // A pending FAMILY membership joins the household through the household-members endpoint: the
        // request must match what the person asked for, and approving them needs roles.
        mockMvc.perform(post("/api/v1/units/{unitId}/household-members", unitId)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + family.membershipId() + "\",\"relationship\":\"FAMILY\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/units/{unitId}/household-members", unitId)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + family.membershipId()
                                + "\",\"relationship\":\"CARETAKER\",\"roles\":[\"TENANT\"]}"))
                .andExpect(status().isConflict());
        assertThat(memberships.getMembership(societyId, family.membershipId()).status())
                .isEqualTo(MembershipStatus.PENDING);
        mockMvc.perform(post("/api/v1/units/{unitId}/household-members", unitId)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + family.membershipId()
                                + "\",\"relationship\":\"FAMILY\",\"movedInOn\":\"2026-11-15\",\"roles\":[\"TENANT\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.membershipId=='" + family.membershipId() + "')].relationship")
                        .value("FAMILY"))
                .andExpect(jsonPath("$.items[?(@.membershipId=='" + family.membershipId() + "')].movedInOn")
                        .value("2026-11-15"));
        assertThat(memberships.getMembership(societyId, family.membershipId()).status())
                .isEqualTo(MembershipStatus.APPROVED);

        MembershipResponse caretaker = requestTenant(societyId, "household-caretaker-" + UUID.randomUUID(), "HH-102");
        memberships.approve(societyId, caretaker.membershipId(), Set.of(Role.TENANT), secretaryUid);
        mockMvc.perform(post("/api/v1/units/{unitId}/household-members", unitId)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + caretaker.membershipId()
                                + "\",\"relationship\":\"CARETAKER\",\"roles\":[\"TENANT\"]}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/units/{unitId}/household-members", unitId)
                        .with(token)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + caretaker.membershipId()
                                + "\",\"relationship\":\"CARETAKER\",\"movedInOn\":\"2026-12-01\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/units/{unitId}/residents", unitId).with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[1].relationship").value("CARETAKER"))
                .andExpect(jsonPath("$.items[1].movedInOn").value("2026-12-01"));
        assertThat(units.owners(societyId, unitId).items())
                .as("family and caretakers live there without owning it")
                .singleElement()
                .satisfies(own -> assertThat(own.membershipId()).isEqualTo(owner.membershipId()));

        UUID otherSociety = createSociety();
        String otherSecretaryUid = "household-other-secretary-" + UUID.randomUUID();
        MembershipResponse otherSecretary = requestResident(otherSociety, otherSecretaryUid, "OTHER-SECRETARY");
        memberships.approve(otherSociety, otherSecretary.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        RequestPostProcessor outsider = secretaryToken(otherSociety, otherSecretaryUid, otherSecretary.membershipId());
        mockMvc.perform(get("/api/v1/units/{unitId}/owners", unitId).with(outsider))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/units/{unitId}/residents", unitId).with(outsider))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/units/{unitId}/household-members", unitId)
                        .with(outsider)
                        .contentType("application/json")
                        .content("{\"membershipId\":\"" + otherSecretary.membershipId()
                                + "\",\"relationship\":\"FAMILY\"}"))
                .andExpect(status().isNotFound());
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
        // A tenant secretary: vacating would suspend them, which would leave the society without one.
        MembershipResponse secretary = requestTenant(societyId, secretaryUid, "ONLY-SECRETARY");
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
                        UnitRelationship.TENANT),
                "Test Member",
                null);
    }

    private MembershipResponse requestForUnit(
            UUID societyId, String firebaseUid, UUID unitId, UnitRelationship relationship) {
        return memberships.requestMembership(
                firebaseUid,
                "+919876543210",
                societyId,
                MembershipType.RESIDENT,
                new UnitApplicationRequest(unitId, null, relationship),
                "Test Member",
                null);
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
