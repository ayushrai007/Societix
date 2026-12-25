package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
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
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-51, review of #62: outsourced staff join through the ordinary onboarding request as {@code STAFF},
 * the Secretary gives them only staff roles, and an accountant never also holds a checker role.
 */
// These tests drive claims sync themselves; the outbox poller would call the shared claims mock on its own thread.
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class StaffOnboardingIT {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired SocietyOnboardingService societies;
    @Autowired MembershipService memberships;
    @Autowired JsonMapper jsonMapper;

    @MockitoBean FirebaseClaimsClient firebaseClaims;

    @BeforeEach
    void firebaseIsConfigured() {
        Mockito.when(firebaseClaims.isConfigured()).thenReturn(true);
    }

    @Test
    void anOutsourcedAccountantJoinsAsStaffAndDraftsButNeverApproves() throws Exception {
        UUID society = society();
        RequestPostProcessor secretary = secretary(society);

        String accountantUid = "staff-accountant-" + UUID.randomUUID();
        request(accountantUid, "{\"societyId\":\"" + society + "\",\"displayName\":\"Staff Member\",\"membershipType\":\"STAFF\","
                        + "\"unitApplication\":{\"proposedUnit\":{\"unitLabel\":\"X-1\"},\"relationship\":\"OWNER\"}}")
                .andExpect(status().isBadRequest());
        JsonNode pending = json(request(accountantUid, "{\"societyId\":\"" + society + "\",\"displayName\":\"Staff Member\",\"membershipType\":\"STAFF\"}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING")));
        UUID membership = UUID.fromString(pending.get("membershipId").stringValue());

        mvc.perform(get("/api/v1/membership-requests/pending").with(secretary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.membershipId == '" + membership + "')].membershipType").value("STAFF"))
                .andExpect(jsonPath("$.items[?(@.membershipId == '" + membership + "')].unitApplication").value(
                        org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())));

        approve(secretary, membership, "{\"roles\":[\"OWNER\"],\"expectedVersion\":0}").andExpect(status().isBadRequest());
        approve(secretary, membership, "{\"roles\":[\"ACCOUNTANT\",\"COMMITTEE_MEMBER\"],\"expectedVersion\":0}")
                .andExpect(status().isBadRequest());
        approve(secretary, membership, "{\"roles\":[\"ACCOUNTANT\"],\"unitId\":\"" + UUID.randomUUID()
                        + "\",\"expectedVersion\":0}")
                .andExpect(status().isBadRequest());
        JsonNode approved = json(approve(secretary, membership, "{\"roles\":[\"ACCOUNTANT\"],\"expectedVersion\":0}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED")));
        long version = approved.get("authorizationVersion").asLong();
        assertThat(inTenant(society, () -> jdbc.queryForObject(
                        "SELECT count(*) FROM unit_occupancy WHERE membership_id = ?", Integer.class, membership)))
                .as("staff get no unit")
                .isZero();

        // The approved staff member's real membership drafts a payout but cannot approve or execute it.
        RequestPostProcessor accountant = token(accountantUid, society, version, Role.ACCOUNTANT);
        UUID vendor = inTenant(society, () -> VendorTestData.vendorWithBankAccount(jdbc, society, "Lift service"));
        JsonNode payout = json(mvc.perform(post("/api/v1/payouts").with(accountant)
                        .header("Idempotency-Key", "staff-draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"vendorId\":\"" + vendor + "\",\"payoutDate\":\"2026-11-23\",\"baseAmountMinor\":1000,"
                                + "\"gstInputTaxMinor\":0,\"tdsWithheldMinor\":0}"))
                .andExpect(status().isCreated()));
        UUID payoutId = UUID.fromString(payout.get("id").stringValue());
        mvc.perform(post("/api/v1/payouts/{id}/approve", payoutId).with(accountant)
                        .header("Idempotency-Key", "staff-approve").header("If-Match", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/payouts/{id}/execute", payoutId).with(accountant)
                        .header("Idempotency-Key", "staff-execute").header("If-Match", "1"))
                .andExpect(status().isForbidden());

        // Later role changes keep the same limits.
        roles(secretary, membership, "{\"roles\":[\"ACCOUNTANT\",\"TREASURER\"],\"expectedVersion\":" + version + "}")
                .andExpect(status().isBadRequest());
        roles(secretary, membership, "{\"roles\":[\"OWNER\"],\"expectedVersion\":" + version + "}")
                .andExpect(status().isBadRequest());
        roles(secretary, membership, "{\"roles\":[\"ACCOUNTANT\",\"FACILITY_MANAGER\"],\"expectedVersion\":" + version + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles").value(org.hamcrest.Matchers.containsInAnyOrder("ACCOUNTANT", "FACILITY_MANAGER")));
    }

    @Test
    void aFacilityManagerJoinsAsStaffWithNoFinanceAccess() throws Exception {
        UUID society = society();
        RequestPostProcessor secretary = secretary(society);
        String managerUid = "staff-manager-" + UUID.randomUUID();
        UUID membership = UUID.fromString(json(request(managerUid,
                        "{\"societyId\":\"" + society + "\",\"displayName\":\"Staff Member\",\"membershipType\":\"STAFF\"}")
                .andExpect(status().isAccepted())).get("membershipId").stringValue());
        long version = json(approve(secretary, membership, "{\"roles\":[\"FACILITY_MANAGER\"],\"expectedVersion\":0}")
                .andExpect(status().isOk())).get("authorizationVersion").asLong();

        RequestPostProcessor manager = token(managerUid, society, version, Role.FACILITY_MANAGER);
        mvc.perform(get("/api/v1/vendors").with(manager)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/me/capabilities").with(manager))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles").value(org.hamcrest.Matchers.contains("FACILITY_MANAGER")));
    }

    @Test
    void aResidentCanTakeAStaffRoleButAnAccountantIsNeverAlsoAChecker() throws Exception {
        UUID society = society();
        RequestPostProcessor secretary = secretary(society);
        MembershipResponse resident = memberships.requestMembership("staff-resident-" + UUID.randomUUID(),
                "+919876543212", society, MembershipType.RESIDENT, unit(), "Test Member", null);
        long version = memberships.approve(society, resident.membershipId(), Set.of(Role.OWNER), "secretary")
                .authorizationVersion();

        for (String checker : List.of("SECRETARY", "TREASURER", "COMMITTEE_MEMBER", "AUDITOR")) {
            roles(secretary, resident.membershipId(),
                            "{\"roles\":[\"OWNER\",\"ACCOUNTANT\",\"" + checker + "\"],\"expectedVersion\":" + version + "}")
                    .andExpect(status().isBadRequest());
        }
        roles(secretary, resident.membershipId(),
                        "{\"roles\":[\"OWNER\",\"FACILITY_MANAGER\"],\"expectedVersion\":" + version + "}")
                .andExpect(status().isOk());
    }

    private RequestPostProcessor secretary(UUID society) {
        String uid = "staff-secretary-" + UUID.randomUUID();
        MembershipResponse requested = memberships.requestMembership(
                uid, "+919876543210", society, MembershipType.RESIDENT, unit(), "Test Member", null);
        long version = memberships.approve(society, requested.membershipId(), Set.of(Role.SECRETARY), "platform-admin")
                .authorizationVersion();
        return token(uid, society, version, Role.SECRETARY);
    }

    private RequestPostProcessor token(String uid, UUID society, long version, Role role) {
        UUID identity = jdbc.queryForObject("SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, uid);
        return jwt().jwt(token -> token.subject(uid)
                        .claim("userId", identity.toString())
                        .claim("tenantId", society.toString())
                        .claim("authorizationVersion", version)
                        .claim("membershipAuthorizationVersion", version)
                        .claim("roles", List.of(role.name())))
                .authorities(new SimpleGrantedAuthority(role.authority()));
    }

    private ResultActions request(String uid, String body) throws Exception {
        return mvc.perform(post("/api/v1/onboarding/membership-requests")
                .with(jwt().jwt(token -> token.subject(uid)
                        .claim("phone_number", "+919876543299")
                        .claim("firebase", Map.of("sign_in_provider", "phone"))))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions approve(RequestPostProcessor secretary, UUID membership, String body) throws Exception {
        return mvc.perform(post("/api/v1/membership-requests/{id}/approve", membership).with(secretary)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions roles(RequestPostProcessor secretary, UUID membership, String body) throws Exception {
        return mvc.perform(put("/api/v1/memberships/{id}/roles", membership).with(secretary)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static UnitApplicationRequest unit() {
        return new UnitApplicationRequest(null,
                new ProposedUnitDetails("Flat " + UUID.randomUUID(), "A", "1", BigDecimal.valueOf(900)),
                UnitRelationship.OWNER);
    }

    private UUID society() {
        return societies.onboard(new CreateSocietyRequest("Staff " + UUID.randomUUID(), "1 Test Road", "MH")).getId();
    }

    private <T> T inTenant(UUID society, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
