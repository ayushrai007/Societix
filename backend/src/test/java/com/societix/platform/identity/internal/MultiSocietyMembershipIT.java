package com.societix.platform.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.TestcontainersConfiguration;
import com.societix.platform.identity.api.MembershipResponse;
import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.UnitRelationship;
import com.societix.platform.outbox.OutboxMessage;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.math.BigDecimal;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-15: one person in two societies. They can apply to and be approved in both, their token speaks
 * for the society they selected, and the other society's data stays out of reach until they switch.
 */
// The poller is off: these tests run the claims handler themselves and assert on a mocked Firebase client,
// so a background delivery of the same event would make a "never called" check fail at random.
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class MultiSocietyMembershipIT {

    private final MembershipService memberships;
    private final SocietyOnboardingService societies;
    private final FirebaseClaimsSyncHandler claimsSync;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;
    private final JsonMapper jsonMapper;
    private final MockMvc mockMvc;
    private final UnitAdministrationService units;

    @MockitoBean
    private FirebaseClaimsClient firebaseClaims;

    @Autowired
    MultiSocietyMembershipIT(
            MembershipService memberships,
            SocietyOnboardingService societies,
            FirebaseClaimsSyncHandler claimsSync,
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            JsonMapper jsonMapper,
            MockMvc mockMvc,
            UnitAdministrationService units) {
        this.units = units;
        this.memberships = memberships;
        this.societies = societies;
        this.claimsSync = claimsSync;
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = new TransactionTemplate(transactionManager);
        this.jsonMapper = jsonMapper;
        this.mockMvc = mockMvc;
    }

    @BeforeEach
    void configureFirebaseClaimsClient() {
        when(firebaseClaims.isConfigured()).thenReturn(true);
    }

    @Test
    void personInTwoSocietiesUsesTheSelectedOneAndCanSwitch() throws Exception {
        UUID societyA = createSociety("Alpha Heights");
        UUID societyB = createSociety("Beta Towers");
        String uid = "two-societies-" + UUID.randomUUID();

        MembershipResponse inA = memberships.requestMembership(
                uid, "+919876543230", societyA, MembershipType.RESIDENT, proposedFlat("A-101"), "Test Member", null);
        MembershipResponse approvedA = memberships.approve(
                societyA, inA.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        syncClaims(societyA, inA.membershipId());
        verify(firebaseClaims).setCustomClaims(eq(uid), argThat(claims ->
                societyA.toString().equals(claims.get("tenantId"))));
        assertThat(selectedSociety(uid)).isEqualTo(societyA);

        // Before SOC-15 this second application was refused with 409.
        MembershipResponse inB = memberships.requestMembership(
                uid, "+919876543230", societyB, MembershipType.RESIDENT, proposedFlat("B-202"), "Test Member", null);
        assertThat(inB.status()).isEqualTo(MembershipStatus.PENDING);
        MembershipResponse approvedB = memberships.approve(
                societyB, inB.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        clearInvocations(firebaseClaims);
        syncClaims(societyB, inB.membershipId());
        // Approval in B leaves the token speaking for A, so B's claims are not synchronized yet.
        verify(firebaseClaims, never()).setCustomClaims(any(), any());
        assertThat(memberships.getMembership(societyB, inB.membershipId()).claimsSynchronized()).isFalse();
        assertThat(selectedSociety(uid)).isEqualTo(societyA);

        mockMvc.perform(get("/api/v1/me/memberships").with(phoneToken(uid)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.nextCursor").doesNotExist())
                .andExpect(jsonPath("$.items[0].societyName").value(org.hamcrest.Matchers.startsWith("Alpha Heights")))
                .andExpect(jsonPath("$.items[0].selected").value(true))
                .andExpect(jsonPath("$.items[0].roles[0]").value("SECRETARY"))
                .andExpect(jsonPath("$.items[0].unitLabels[0]").value("A-101"))
                .andExpect(jsonPath("$.items[1].societyName").value(org.hamcrest.Matchers.startsWith("Beta Towers")))
                .andExpect(jsonPath("$.items[1].selected").value(false))
                .andExpect(jsonPath("$.items[1].unitLabels[0]").value("B-202"));

        RequestPostProcessor tokenForA = secretaryToken(uid, societyA, approvedA.authorizationVersion());
        RequestPostProcessor tokenForB = secretaryToken(uid, societyB, approvedB.authorizationVersion());
        mockMvc.perform(get("/api/v1/units").with(tokenForA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].unitLabel").value(org.hamcrest.Matchers.contains("A-101")));
        mockMvc.perform(get("/api/v1/units").with(tokenForB)).andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/session/society").with(phoneToken(uid))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + societyB + "\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.societyId").value(societyB.toString()))
                .andExpect(jsonPath("$.membershipId").value(inB.membershipId().toString()))
                .andExpect(jsonPath("$.tokenRefreshRequired").value(true));
        assertThat(selectedSociety(uid)).isEqualTo(societyB);
        // Selecting the same society again changes nothing.
        mockMvc.perform(post("/api/v1/session/society").with(phoneToken(uid))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + societyB + "\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.authorizationVersion").value(approvedB.authorizationVersion()));
        assertThat(memberships.getMembership(societyB, inB.membershipId()).authorizationVersion())
                .isEqualTo(approvedB.authorizationVersion());

        assertThat(memberships.getMembership(societyB, inB.membershipId()).claimsSynchronized()).isFalse();
        clearInvocations(firebaseClaims);
        syncClaims(societyB, inB.membershipId());
        verify(firebaseClaims).setCustomClaims(eq(uid), argThat(claims ->
                societyB.toString().equals(claims.get("tenantId"))
                        && claims.get("roles").equals(List.of(Role.SECRETARY.name()))));
        assertThat(memberships.getMembership(societyB, inB.membershipId()).claimsSynchronized()).isTrue();

        // B's token now works and sees only B's flat; A's token loses access, and A's data is untouched.
        mockMvc.perform(get("/api/v1/units").with(tokenForB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].unitLabel").value(org.hamcrest.Matchers.contains("B-202")));
        mockMvc.perform(get("/api/v1/units").with(tokenForA)).andExpect(status().isForbidden());
        assertThat(unitLabels(societyA)).containsExactly("A-101");
        assertThat(memberships.getMembership(societyA, inA.membershipId()).status()).isEqualTo(MembershipStatus.APPROVED);
        mockMvc.perform(get("/api/v1/me/memberships").with(phoneToken(uid)))
                .andExpect(jsonPath("$.items[0].selected").value(false))
                .andExpect(jsonPath("$.items[1].selected").value(true));
    }

    /**
     * A claims write for A that is still in flight holds the person's lock, so a switch to B waits for it.
     * B's sync then runs after A's write, and the token ends up speaking for B.
     */
    @Test
    void aSwitchWaitsForAClaimsWriteInFlightAndTheLatestSelectionWins() throws Exception {
        UUID societyA = createSociety("Alpha Heights");
        UUID societyB = createSociety("Beta Towers");
        String uid = "overlapping-switch-" + UUID.randomUUID();
        MembershipResponse inA = memberships.requestMembership(
                uid, "+919876543230", societyA, MembershipType.RESIDENT, proposedFlat("A-101"), "Test Member", null);
        memberships.approve(societyA, inA.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        syncClaims(societyA, inA.membershipId());
        MembershipResponse inB = memberships.requestMembership(
                uid, "+919876543230", societyB, MembershipType.RESIDENT, proposedFlat("B-202"), "Test Member", null);
        memberships.approve(societyB, inB.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        syncClaims(societyB, inB.membershipId());

        java.util.concurrent.CountDownLatch writingA = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch finishA = new java.util.concurrent.CountDownLatch(1);
        List<Object> written = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        org.mockito.Mockito.doAnswer(invocation -> {
                    Map<?, ?> claims = invocation.getArgument(1);
                    if (societyA.toString().equals(claims.get("tenantId"))) {
                        writingA.countDown();
                        finishA.await(30, java.util.concurrent.TimeUnit.SECONDS);
                    }
                    written.add(claims.get("tenantId"));
                    return null;
                })
                .when(firebaseClaims).setCustomClaims(eq(uid), any());

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            // A's claims are rewritten (for example after a role change) and the Firebase call is slow.
            java.util.concurrent.Future<?> syncA = pool.submit(() -> syncClaims(societyA, inA.membershipId()));
            assertThat(writingA.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            java.util.concurrent.Future<?> switchToB = pool.submit(() -> memberships.selectSociety(uid, societyB));
            Thread.sleep(1_000);
            assertThat(switchToB.isDone()).as("the switch waits for A's claims write").isFalse();

            finishA.countDown();
            syncA.get(30, java.util.concurrent.TimeUnit.SECONDS);
            switchToB.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            finishA.countDown();
            pool.shutdownNow();
        }
        syncClaims(societyB, inB.membershipId());

        assertThat(selectedSociety(uid)).isEqualTo(societyB);
        assertThat(written).last().isEqualTo(societyB.toString());
        assertThat(memberships.getMembership(societyB, inB.membershipId()).claimsSynchronized()).isTrue();
    }

    /** Synchronization follows the selected society, and a token for another society never counts as current. */
    @Test
    void switchingBackResetsSynchronizationAndATokenForAnotherSocietyNeedsARefresh() throws Exception {
        UUID societyA = createSociety("Alpha Heights");
        UUID societyB = createSociety("Beta Towers");
        String uid = "sync-status-" + UUID.randomUUID();
        MembershipResponse inA = memberships.requestMembership(
                uid, "+919876543230", societyA, MembershipType.RESIDENT, proposedFlat("A-101"), "Test Member", null);
        MembershipResponse approvedA = memberships.approve(
                societyA, inA.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        syncClaims(societyA, inA.membershipId());
        MembershipResponse inB = memberships.requestMembership(
                uid, "+919876543230", societyB, MembershipType.RESIDENT, proposedFlat("B-202"), "Test Member", null);
        MembershipResponse approvedB = memberships.approve(
                societyB, inB.membershipId(), Set.of(Role.SECRETARY), "platform-admin");
        syncClaims(societyB, inB.membershipId());
        assertThat(approvedB.authorizationVersion()).isEqualTo(approvedA.authorizationVersion());

        // A's token, at the same authorization version as B's membership, does not speak for B.
        var statusInB = memberships.onboardingStatus(uid, societyB, approvedA.authorizationVersion(), societyA.toString());
        assertThat(statusInB.claimsSyncPending()).isTrue();
        assertThat(statusInB.tokenRefreshRequired()).isTrue();
        var statusInA = memberships.onboardingStatus(uid, societyA, approvedA.authorizationVersion(), societyA.toString());
        assertThat(statusInA.claimsSyncPending()).isFalse();
        assertThat(statusInA.tokenRefreshRequired()).isFalse();

        memberships.selectSociety(uid, societyB);
        syncClaims(societyB, inB.membershipId());
        // Back to A: A was synchronized while it was selected before, but the token now speaks for B.
        memberships.selectSociety(uid, societyA);
        assertThat(memberships.getMembership(societyA, inA.membershipId()).claimsSynchronized()).isFalse();
        syncClaims(societyA, inA.membershipId());
        assertThat(memberships.getMembership(societyA, inA.membershipId()).claimsSynchronized()).isTrue();
    }

    @Test
    void selectingASocietyWithoutAnApprovedMembershipIsNotFound() throws Exception {
        UUID home = createSociety("Home Society");
        UUID pendingSociety = createSociety("Pending Society");
        UUID strangerSociety = createSociety("Stranger Society");
        String uid = "select-not-found-" + UUID.randomUUID();
        MembershipResponse inHome = memberships.requestMembership(
                uid, "+919876543231", home, MembershipType.RESIDENT, proposedFlat("H-1"), "Test Member", null);
        memberships.approve(home, inHome.membershipId(), Set.of(Role.OWNER), "platform-admin");
        syncClaims(home, inHome.membershipId());
        memberships.requestMembership(
                uid, "+919876543231", pendingSociety, MembershipType.RESIDENT, proposedFlat("P-1"), "Test Member", null);

        for (UUID society : List.of(pendingSociety, strangerSociety, UUID.randomUUID())) {
            mockMvc.perform(post("/api/v1/session/society").with(phoneToken(uid))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"societyId\":\"" + society + "\"}"))
                    .andExpect(status().isNotFound());
        }
        mockMvc.perform(post("/api/v1/session/society").with(phoneToken(uid))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
        assertThat(selectedSociety(uid)).isEqualTo(home);
    }

    @Test
    void pendingSecondApplicationDoesNotOverwriteTheSelectedSocietyClaims() {
        UUID home = createSociety("Claims Home");
        UUID other = createSociety("Claims Other");
        String uid = "pending-elsewhere-" + UUID.randomUUID();
        MembershipResponse inHome = memberships.requestMembership(
                uid, "+919876543232", home, MembershipType.RESIDENT, proposedFlat("C-1"), "Test Member", null);
        memberships.approve(home, inHome.membershipId(), Set.of(Role.OWNER), "platform-admin");
        syncClaims(home, inHome.membershipId());

        MembershipResponse inOther = memberships.requestMembership(
                uid, "+919876543232", other, MembershipType.RESIDENT, proposedFlat("C-2"), "Test Member", null);
        clearInvocations(firebaseClaims);
        syncClaims(other, inOther.membershipId());

        verify(firebaseClaims, never()).setCustomClaims(any(), any());
        assertThat(selectedSociety(uid)).isEqualTo(home);
    }

    @Test
    void aSecondActiveRequestInTheSameSocietyIsStillAConflict() throws Exception {
        UUID society = createSociety("Same Society");
        String uid = "same-society-twice-" + UUID.randomUUID();
        memberships.requestMembership(
                uid, "+919876543233", society, MembershipType.RESIDENT, proposedFlat("S-1"), "Test Member", null);

        mockMvc.perform(post("/api/v1/onboarding/membership-requests").with(phoneToken(uid))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"societyId\":\"" + society + "\",\"membershipType\":\"RESIDENT\",\"displayName\":\"Test Member\","
                                + "\"unitApplication\":{\"proposedUnit\":{\"unitLabel\":\"S-2\"},\"relationship\":\"OWNER\"}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
    }

    /**
     * Review of #58: since SOC-17 an owner need not live in the unit. Their societies list the units they
     * own today as well as the ones they live in.
     */
    @Test
    void aNonResidentOwnerSeesTheUnitsTheyOwnInEachSociety() throws Exception {
        UUID home = createSociety("Gamma Residency");
        UUID investment = createSociety("Delta Enclave");
        String uid = "owner-elsewhere-" + UUID.randomUUID();

        MembershipResponse inHome = memberships.requestMembership(
                uid, "+919876543240", home, MembershipType.RESIDENT, proposedFlat("G-11"), "Test Member", null);
        memberships.approve(home, inHome.membershipId(), Set.of(Role.OWNER), "platform-admin");
        MembershipResponse inInvestment = memberships.requestMembership(
                uid, "+919876543240", investment, MembershipType.RESIDENT, proposedFlat("D-21"), "Test Member", null);
        memberships.approve(investment, inInvestment.membershipId(), Set.of(Role.OWNER), "platform-admin");

        // The owner moves out of D-21 and keeps it; they also own D-22, which they never lived in.
        UUID d21 = unitId(investment, "D-21");
        units.updateLifecycle(investment, d21, com.societix.platform.identity.domain.UnitLifecycleState.VACANT,
                unitVersion(investment, d21));
        UUID d22 = UUID.randomUUID();
        transactions.executeWithoutResult(transaction -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, investment.toString());
            jdbcTemplate.update("INSERT INTO society_unit(id, tenant_id, unit_label, lifecycle_state) VALUES (?, ?, 'D-22', 'VACANT')",
                    d22, investment);
        });
        units.addOwner(investment, d22, new com.societix.platform.identity.api.AddUnitOwnerRequest(
                inInvestment.membershipId(), 10000, null));
        assertThat(memberships.getMembership(investment, inInvestment.membershipId()).status())
                .isEqualTo(MembershipStatus.APPROVED);

        mockMvc.perform(get("/api/v1/me/memberships").with(phoneToken(uid)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].societyName").value(org.hamcrest.Matchers.startsWith("Delta Enclave")))
                .andExpect(jsonPath("$.items[0].unitLabels").value(org.hamcrest.Matchers.contains("D-21", "D-22")))
                .andExpect(jsonPath("$.items[1].societyName").value(org.hamcrest.Matchers.startsWith("Gamma Residency")))
                .andExpect(jsonPath("$.items[1].unitLabels").value(org.hamcrest.Matchers.contains("G-11")));
    }

    private UUID unitId(UUID societyId, String label) {
        return transactions.execute(transaction -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbcTemplate.queryForObject(
                    "SELECT id FROM society_unit WHERE tenant_id = ? AND unit_label = ?", UUID.class, societyId, label);
        });
    }

    private long unitVersion(UUID societyId, UUID unitId) {
        return transactions.execute(transaction -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbcTemplate.queryForObject("SELECT version FROM society_unit WHERE id = ?", Long.class, unitId);
        });
    }

    private void syncClaims(UUID societyId, UUID membershipId) {
        var payload = jsonMapper.createObjectNode().put("membershipId", membershipId.toString());
        transactions.executeWithoutResult(transaction -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            claimsSync.handle(new OutboxMessage(
                    UUID.randomUUID(), societyId, MembershipService.CLAIMS_SYNC_EVENT, payload, Instant.now()));
        });
    }

    private List<String> unitLabels(UUID societyId) {
        return transactions.execute(transaction -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
            return jdbcTemplate.queryForList(
                    "SELECT unit_label FROM society_unit WHERE tenant_id = ? ORDER BY unit_label", String.class, societyId);
        });
    }

    private UUID selectedSociety(String uid) {
        return jdbcTemplate.queryForObject(
                "SELECT selected_society_id FROM identity_account WHERE firebase_uid = ?", UUID.class, uid);
    }

    private UnitApplicationRequest proposedFlat(String label) {
        return new UnitApplicationRequest(
                null, new ProposedUnitDetails(label, "A", "1", BigDecimal.valueOf(900)), UnitRelationship.OWNER);
    }

    private UUID createSociety(String name) {
        return societies.onboard(new CreateSocietyRequest(name + " " + UUID.randomUUID(), "1 Test Road", "MH")).getId();
    }

    private UUID identityId(String firebaseUid) {
        return jdbcTemplate.queryForObject("SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, firebaseUid);
    }

    private RequestPostProcessor phoneToken(String firebaseUid) {
        return jwt().jwt(token -> token.subject(firebaseUid)
                .claim("phone_number", "+919876543230")
                .claim("firebase", Map.of("sign_in_provider", "phone")));
    }

    private RequestPostProcessor secretaryToken(String firebaseUid, UUID societyId, long authorizationVersion) {
        return jwt().jwt(token -> token.subject(firebaseUid)
                        .claim("userId", identityId(firebaseUid).toString())
                        .claim("tenantId", societyId.toString())
                        .claim("authorizationVersion", authorizationVersion)
                        .claim("membershipAuthorizationVersion", authorizationVersion)
                        .claim("roles", List.of(Role.SECRETARY.name())))
                .authorities(new SimpleGrantedAuthority(Role.SECRETARY.authority()));
    }
}
