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
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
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
    private final JdbcTemplate jdbc;
    private final MockMvc mockMvc;

    @MockitoBean
    private FirebaseClaimsClient firebaseClaims;

    @Autowired
    UnitAdministrationIT(
            MembershipService memberships,
            SocietyOnboardingService societies,
            UnitAdministrationService units,
            JdbcTemplate jdbc,
            MockMvc mockMvc) {
        this.memberships = memberships;
        this.societies = societies;
        this.units = units;
        this.jdbc = jdbc;
        this.mockMvc = mockMvc;
    }

    @BeforeEach
    void configureClaimsClient() {
        org.mockito.Mockito.when(firebaseClaims.isConfigured()).thenReturn(true);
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
                                {"unitLabel":"A-101-R","wing":"A","floorLabel":"1","carpetAreaSqft":925.50}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unitLabel").value("A-101-R"));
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

        mockMvc.perform(get("/api/v1/units")
                        .with(secretaryToken(firstSociety, secretaryUid, pending.membershipId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].unitLabel").value("TENANT-A"))
                .andExpect(jsonPath("$.totalElements").value(1));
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
                                {"unitLabel":"TENANT-B-HACKED","wing":"H","floorLabel":"9","carpetAreaSqft":999.00}
                                """))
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
                        UnitRelationship.OWNER));
    }

    private UUID createSociety() {
        return societies.onboard(new CreateSocietyRequest(
                        "Unit Administration Test " + UUID.randomUUID(), "1 Test Road", "MH"))
                .getId();
    }
}
