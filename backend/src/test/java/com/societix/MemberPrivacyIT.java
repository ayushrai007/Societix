package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.identity.api.MembershipResponse;
import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.UnitRelationship;
import com.societix.platform.identity.internal.FirebaseClaimsClient;
import com.societix.platform.identity.internal.MembershipService;
import com.societix.platform.notification.internal.MembershipResidentContactResolver;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** SOC-142: masked member list, logged phone reveal, consent choices and the resident directory. */
// These tests drive claims sync themselves; the outbox poller would call the shared claims mock on its own thread.
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class MemberPrivacyIT {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired MembershipService memberships;
    @Autowired SocietyOnboardingService onboarding;
    @Autowired MembershipResidentContactResolver contacts;
    @Autowired JsonMapper jsonMapper;
    @Autowired com.societix.platform.identity.internal.UnitAdministrationService units;

    @MockitoBean FirebaseClaimsClient firebaseClaims;

    @BeforeEach
    void claims() {
        when(firebaseClaims.isConfigured()).thenReturn(true);
    }

    @Test
    void theMemberListMasksPhonesAndPagesWithFilters() throws Exception {
        Society s = society();
        mvc.perform(get("/api/v1/memberships").with(s.secretary.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(4))
                .andExpect(jsonPath("$.items[*].verifiedPhoneNumber").isEmpty())
                .andExpect(jsonPath("$.items[?(@.membershipId == '" + s.asha.membership + "')].phoneMasked")
                        .value("+********3401"))
                .andExpect(jsonPath("$.items[?(@.membershipId == '" + s.asha.membership + "')].unitLabels[0]")
                        .value("A-101"));

        memberships.setSuspended(s.id, s.ravi.membership, true);
        mvc.perform(get("/api/v1/memberships").param("status", "SUSPENDED").with(s.secretary.token()))
                .andExpect(jsonPath("$.items[*].membershipId").value(Matchers.contains(s.ravi.membership.toString())));
        mvc.perform(get("/api/v1/memberships").param("role", "OWNER").with(s.secretary.token()))
                .andExpect(jsonPath("$.items[*].membershipId").value(Matchers.contains(s.asha.membership.toString())));
        mvc.perform(get("/api/v1/memberships").param("unitId", unitOf(s.id, "A-101").toString()).with(s.secretary.token()))
                .andExpect(jsonPath("$.items[*].membershipId").value(Matchers.contains(s.asha.membership.toString())));
        mvc.perform(get("/api/v1/memberships").param("text", "b-2").with(s.secretary.token()))
                .andExpect(jsonPath("$.items[*].membershipId").value(Matchers.contains(s.ravi.membership.toString())));
        mvc.perform(get("/api/v1/memberships").param("status", "PENDING").with(s.secretary.token()))
                .andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/v1/memberships").param("text", "x".repeat(65)).with(s.secretary.token()))
                .andExpect(status().isBadRequest());

        String first = mvc.perform(get("/api/v1/memberships").param("limit", "3").with(s.secretary.token()))
                .andExpect(jsonPath("$.items.length()").value(3))
                .andReturn().getResponse().getContentAsString();
        mvc.perform(get("/api/v1/memberships").param("limit", "3")
                        .param("cursor", jsonMapper.readTree(first).get("nextCursor").stringValue())
                        .with(s.secretary.token()))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
    }

    @Test
    void aPhoneRevealReturnsTheFullNumberAndWritesAnAccessLogRow() throws Exception {
        Society s = society();
        Society other = society();
        mvc.perform(post("/api/v1/memberships/{id}/phone-reveal", s.asha.membership).with(s.secretary.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"purpose\":\"Courier at the gate\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phoneNumber").value("+919876543401"));
        Map<String, Object> row = inTenant(s.id, () -> jdbc.queryForMap(
                "SELECT kind, subject_type, subject_id, purpose, actor_membership_id FROM access_log WHERE kind = 'PHONE_REVEAL'"));
        assertThat(row).containsEntry("subject_type", "society_membership").containsEntry("subject_id", s.asha.membership)
                .containsEntry("purpose", "Courier at the gate").containsEntry("actor_membership_id", s.secretary.membership);

        mvc.perform(post("/api/v1/memberships/{id}/phone-reveal", s.asha.membership).with(s.secretary.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"purpose\":\" \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/memberships/{id}/phone-reveal", other.asha.membership).with(s.secretary.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"purpose\":\"Wrong society\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/memberships/{id}/phone-reveal", s.ravi.membership).with(s.asha.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"purpose\":\"Curious\"}"))
                .andExpect(status().isForbidden());
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                        "SELECT count(*) FROM access_log WHERE kind = 'PHONE_REVEAL'", Integer.class)))
                .isEqualTo(1);
    }

    @Test
    void theDirectoryAppliesEachResidentsChoiceAndKeepsItsHistory() throws Exception {
        Society s = society();
        mvc.perform(get("/api/v1/directory").with(s.asha.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[*].phoneNumber").value(Matchers.everyItem(Matchers.nullValue())));
        mvc.perform(get("/api/v1/me/privacy").with(s.ravi.token()))
                .andExpect(jsonPath("$.directoryPhone").value("HIDDEN"))
                .andExpect(jsonPath("$.history.length()").value(0));

        mvc.perform(put("/api/v1/me/privacy").with(s.ravi.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"directoryPhone\":\"MEMBERS\"}"))
                .andExpect(jsonPath("$.directoryPhone").value("MEMBERS"))
                .andExpect(jsonPath("$.history.length()").value(1));
        mvc.perform(put("/api/v1/me/privacy").with(s.ravi.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"directoryPhone\":\"MEMBERS\"}"))
                .andExpect(jsonPath("$.history.length()").value(1));
        mvc.perform(get("/api/v1/directory").param("text", "B-202").with(s.asha.token()))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].phoneNumber").value("+919876543402"))
                .andExpect(jsonPath("$.items[0].unitLabels[0]").value("B-202"));

        mvc.perform(put("/api/v1/me/privacy").with(s.ravi.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"directoryPhone\":\"HIDDEN\"}"))
                .andExpect(jsonPath("$.directoryPhone").value("HIDDEN"))
                .andExpect(jsonPath("$.history[*].value").value(Matchers.contains("HIDDEN", "MEMBERS")));
        mvc.perform(get("/api/v1/directory").param("text", "B-202").with(s.asha.token()))
                .andExpect(jsonPath("$.items[0].phoneNumber").doesNotExist());
        mvc.perform(put("/api/v1/me/privacy").with(s.ravi.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"directoryPhone\":\"EVERYONE\"}"))
                .andExpect(status().isBadRequest());

        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                        "SELECT count(*) FROM access_log WHERE kind = 'DIRECTORY_SEARCH'", Integer.class)))
                .isEqualTo(3);
        mvc.perform(get("/api/v1/directory").with(s.guard.token())).andExpect(status().isForbidden());
        assertThatThrownBy(() -> inTenant(s.id, () -> jdbc.update("UPDATE member_consent_event SET value = 'MEMBERS'")))
                .rootCause().hasMessageMatching("(?s).*(append-only|permission denied).*");
    }

    /**
     * Review of #64: since SOC-17 an owner need not live in the unit. The directory and the Secretary's
     * list show the units such an owner owns, match them by unit, and show the member's name (SOC-16).
     */
    @Test
    void anOwnerWithoutACurrentStayIsListedWithTheirUnitAndName() throws Exception {
        Society s = society();
        UUID a101 = unitOf(s.id, "A-101");
        units.updateLifecycle(s.id, a101, com.societix.platform.identity.domain.UnitLifecycleState.VACANT,
                inTenant(s.id, () -> jdbc.queryForObject("SELECT version FROM society_unit WHERE id = ?", Long.class, a101)));
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                        "SELECT count(*) FROM unit_occupancy WHERE membership_id = ? AND ended_at IS NULL",
                        Integer.class, s.asha.membership)))
                .as("Asha no longer lives in A-101 but still owns it")
                .isZero();

        mvc.perform(get("/api/v1/directory").param("text", "a-10").with(s.ravi.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].membershipId").value(Matchers.contains(s.asha.membership.toString())))
                .andExpect(jsonPath("$.items[0].displayName").value("Member 3401"))
                .andExpect(jsonPath("$.items[0].unitLabels").value(Matchers.contains("A-101")));
        mvc.perform(get("/api/v1/memberships").param("unitId", a101.toString()).with(s.secretary.token()))
                .andExpect(jsonPath("$.items[*].membershipId").value(Matchers.contains(s.asha.membership.toString())))
                .andExpect(jsonPath("$.items[0].displayName").value("Member 3401"))
                .andExpect(jsonPath("$.items[0].unitLabels").value(Matchers.contains("A-101")));
        mvc.perform(get("/api/v1/memberships").param("text", "a-101").with(s.secretary.token()))
                .andExpect(jsonPath("$.items[*].membershipId").value(Matchers.contains(s.asha.membership.toString())));
    }

    @Test
    void hidingThePhoneKeepsNotificationsAndTheResidentsOwnAccess() throws Exception {
        Society s = society();
        mvc.perform(put("/api/v1/me/privacy").with(s.ravi.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"directoryPhone\":\"HIDDEN\"}"))
                .andExpect(status().isOk());
        assertThat(inTenant(s.id, () -> contacts.resolveWhatsAppNumber(s.id, s.ravi.identity)))
                .isEqualTo("+919876543402");
        mvc.perform(get("/api/v1/directory").with(s.ravi.token())).andExpect(status().isOk());
    }

    private record Member(UUID identity, UUID membership, RequestPostProcessor token) {}

    private record Society(UUID id, Member secretary, Member asha, Member ravi, Member guard) {}

    private Society society() {
        UUID id = onboarding.onboard(new CreateSocietyRequest("Privacy " + UUID.randomUUID(), "1 Test Road", "MH")).getId();
        Member secretary = member(id, "+919876543400", MembershipType.RESIDENT, "S-1", UnitRelationship.OWNER, Role.SECRETARY);
        Member asha = member(id, "+919876543401", MembershipType.RESIDENT, "A-101", UnitRelationship.OWNER, Role.OWNER);
        Member ravi = member(id, "+919876543402", MembershipType.RESIDENT, "B-202", UnitRelationship.TENANT, Role.TENANT);
        Member guard = member(id, "+919876543403", MembershipType.SECURITY_GUARD, null, null, Role.GUARD);
        return new Society(id, secretary, asha, ravi, guard);
    }

    private Member member(UUID society, String phone, MembershipType type, String unit, UnitRelationship relationship, Role role) {
        String uid = "privacy-" + UUID.randomUUID();
        UnitApplicationRequest application = unit == null ? null
                : new UnitApplicationRequest(null, new ProposedUnitDetails(unit, "A", "1", BigDecimal.valueOf(800)), relationship);
        MembershipResponse pending = memberships.requestMembership(uid, phone, society, type, application, "Member " + phone.substring(phone.length() - 4), null);
        MembershipResponse approved = memberships.approve(society, pending.membershipId(), Set.of(role), "platform-admin");
        UUID identity = jdbc.queryForObject("SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, uid);
        RequestPostProcessor token = jwt().jwt(jwt -> jwt.subject(uid)
                        .claim("userId", identity.toString()).claim("tenantId", society.toString())
                        .claim("authorizationVersion", approved.authorizationVersion())
                        .claim("membershipAuthorizationVersion", approved.authorizationVersion())
                        .claim("roles", List.of(role.name())))
                .authorities(new SimpleGrantedAuthority(role.authority()));
        return new Member(identity, pending.membershipId(), token);
    }

    private UUID unitOf(UUID society, String label) {
        return inTenant(society, () -> jdbc.queryForObject(
                "SELECT id FROM society_unit WHERE unit_label = ?", UUID.class, label));
    }

    private <T> T inTenant(UUID society, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
