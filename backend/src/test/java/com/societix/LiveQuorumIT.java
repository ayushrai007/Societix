package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.hamcrest.Matchers;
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
 * SOC-161 live quorum on the plan Kanha chose on 2026-12-25: a voter pool per meeting, a vote weighting
 * per society, the flat's primary owner casting its vote, no proxies, and a warning when a binding
 * meeting's pool includes tenants.
 *
 * <p>The society: A-101 owned by Asha (first) and Bhavesh (added later), B-202 owned by Chitra with Dev
 * renting a room there, C-303 rented by Esha with no owner on the app, and D-404 owned by Farah, the
 * Secretary.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LiveQuorumIT {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired SocietyOnboardingService societies;
    @Autowired MembershipService memberships;
    @Autowired JsonMapper jsonMapper;
    @Autowired com.societix.platform.identity.internal.UnitAdministrationService units;
    @Autowired com.societix.governance.internal.LiveQuorumService liveQuorum;

    @MockitoBean FirebaseClaimsClient firebaseClaims;

    @BeforeEach
    void firebaseIsConfigured() {
        Mockito.when(firebaseClaims.isConfigured()).thenReturn(true);
    }

    private record Member(UUID membership, RequestPostProcessor token) {}

    private record Society(UUID id, Member asha, Member bhavesh, Member chitra, Member dev, Member esha, Member farah) {}

    @Test
    void ownersVoteOncePerFlatThroughThePrimaryOwnerAndAttendanceCountsLive() throws Exception {
        Society s = society();
        UUID meeting = meeting(s, "AGM");
        voting(s, meeting).andExpect(jsonPath("$.voterPool").value("ALL_OWNERS"))
                .andExpect(jsonPath("$.tenantsIncluded").value(false))
                .andExpect(jsonPath("$.warnings").isEmpty())
                .andExpect(jsonPath("$.rollFrozen").value(false));
        mvc.perform(get("/api/v1/meetings/{id}/quorum", meeting).with(s.farah.token))
                .andExpect(status().isConflict());

        issueNotice(s, meeting);
        quorum(s, meeting)
                .andExpect(jsonPath("$.voteWeighting").value("PER_FLAT"))
                .andExpect(jsonPath("$.totalWeight").value(3))
                .andExpect(jsonPath("$.quorumRequired").value(2))
                .andExpect(jsonPath("$.quorumRule").value("MAHARASHTRA_DEFAULT"))
                .andExpect(jsonPath("$.presentWeight").value(0))
                .andExpect(jsonPath("$.quorumMet").value(false));
        mvc.perform(get("/api/v1/meetings/{id}/voter-roll", meeting).with(s.farah.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].membershipId").value(Matchers.containsInAnyOrder(
                        s.asha.membership.toString(), s.chitra.membership.toString(), s.farah.membership.toString())))
                .andExpect(jsonPath("$.items[*].unitLabel").value(Matchers.containsInAnyOrder("A-101", "B-202", "D-404")));

        // Bhavesh co-owns A-101, but Asha, recorded first, casts the flat's vote.
        checkIn(s, meeting, s.bhavesh).andExpect(status().isConflict());
        checkIn(s, meeting, s.asha).andExpect(status().isOk())
                .andExpect(jsonPath("$.presentWeight").value(1))
                .andExpect(jsonPath("$.quorumMet").value(false));
        checkIn(s, meeting, s.asha).andExpect(jsonPath("$.presentWeight").value(1));
        checkIn(s, meeting, s.farah).andExpect(jsonPath("$.presentWeight").value(2))
                .andExpect(jsonPath("$.quorumMet").value(true));
        mvc.perform(delete("/api/v1/meetings/{id}/attendance/{m}", meeting, s.farah.membership).with(s.farah.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.presentWeight").value(1))
                .andExpect(jsonPath("$.quorumMet").value(false));
        checkIn(s, meeting, s.farah).andExpect(jsonPath("$.quorumMet").value(true));
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                        "SELECT count(*) FROM governance_meeting_attendance WHERE meeting_id = ?", Integer.class, meeting)))
                .as("a check-out and a new check-in keep the history")
                .isEqualTo(3);

        // The roll is frozen with the notice.
        setVoting(s, meeting, "ALL_RESIDENTS", null, 0).andExpect(status().isConflict());
        mvc.perform(put("/api/v1/meetings/{id}/attendance/{m}", meeting, s.asha.membership).with(s.asha.token))
                .andExpect(status().isForbidden());
    }

    @Test
    void aPoolWithTenantsIsAllowedWithAWarningAndCanCountPeople() throws Exception {
        Society s = society();
        mvc.perform(put("/api/v1/governance/voting-policy").with(s.farah.token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"voteWeighting\":\"PER_RESIDENT\",\"expectedVersion\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        UUID election = meeting(s, "COMMITTEE_ELECTION");
        setVoting(s, election, "ALL_RESIDENTS", null, 1).andExpect(status().isConflict());
        setVoting(s, election, "ALL_RESIDENTS", null, 0)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meetingType").value("COMMITTEE_ELECTION"))
                .andExpect(jsonPath("$.tenantsIncluded").value(true))
                .andExpect(jsonPath("$.warnings[0].code").value("POOL_WIDER_THAN_MEMBERS"));

        issueNotice(s, election);
        quorum(s, election)
                .andExpect(jsonPath("$.voteWeighting").value("PER_RESIDENT"))
                .andExpect(jsonPath("$.totalWeight").value(6))
                .andExpect(jsonPath("$.quorumRequired").value(4))
                .andExpect(jsonPath("$.tenantsIncluded").value(true))
                .andExpect(jsonPath("$.warnings[0].code").value("POOL_WIDER_THAN_MEMBERS"));
        checkIn(s, election, s.dev).andExpect(jsonPath("$.presentWeight").value(1));

        // A later change of weighting leaves the frozen roll as it was.
        mvc.perform(put("/api/v1/governance/voting-policy").with(s.farah.token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"voteWeighting\":\"PER_FLAT\",\"expectedVersion\":1}"))
                .andExpect(status().isOk());
        quorum(s, election).andExpect(jsonPath("$.totalWeight").value(6));
    }

    @Test
    void residentsCountedPerFlatGiveAnUnownedFlatToItsResident() throws Exception {
        Society s = society();
        UUID meeting = meeting(s, "EGM");
        setVoting(s, meeting, "ALL_RESIDENTS", null, 0).andExpect(status().isOk());
        issueNotice(s, meeting);
        quorum(s, meeting).andExpect(jsonPath("$.totalWeight").value(4));
        mvc.perform(get("/api/v1/meetings/{id}/voter-roll", meeting).with(s.farah.token))
                .andExpect(jsonPath("$.items[?(@.unitLabel == 'B-202')].membershipId").value(
                        Matchers.contains(s.chitra.membership.toString())))
                .andExpect(jsonPath("$.items[?(@.unitLabel == 'C-303')].membershipId").value(
                        Matchers.contains(s.esha.membership.toString())));
    }

    @Test
    void theSecretaryCanSetTheQuorumAndCountOnlyTheCommittee() throws Exception {
        Society s = society();
        UUID meeting = meeting(s, "AGM");
        setVoting(s, meeting, "COMMITTEE_MEMBERS", 1, 0)
                .andExpect(jsonPath("$.warnings").isEmpty())
                .andExpect(jsonPath("$.quorumRequired").value(1));
        issueNotice(s, meeting);
        quorum(s, meeting)
                .andExpect(jsonPath("$.totalWeight").value(1))
                .andExpect(jsonPath("$.quorumRequired").value(1))
                .andExpect(jsonPath("$.quorumRule").value("SET_BY_SECRETARY"));
        checkIn(s, meeting, s.farah).andExpect(jsonPath("$.quorumMet").value(true));
    }

    /**
     * Review of #79: a share split ends the owners' rows and starts new ones on the same day, so the new
     * rows can't decide who was recorded first. The flat keeps Asha, its first owner, as the voter.
     */
    @Test
    void aShareSplitKeepsTheFirstOwnerAsTheFlatsVoter() throws Exception {
        Society s = society();
        UUID a101 = unitId(s.id, "A-101");
        long version = units.owners(s.id, a101).version();
        units.setOwnershipShares(s.id, a101, new com.societix.platform.identity.api.OwnershipSharesRequest(
                java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")),
                List.of(new com.societix.platform.identity.api.OwnershipSharesRequest.Share(s.bhavesh.membership, 6000),
                        new com.societix.platform.identity.api.OwnershipSharesRequest.Share(s.asha.membership, 4000)),
                version));
        UUID meeting = meeting(s, "AGM");
        issueNotice(s, meeting);
        mvc.perform(get("/api/v1/meetings/{id}/voter-roll", meeting).with(s.farah.token))
                .andExpect(jsonPath("$.items[?(@.unitLabel == 'A-101')].membershipId").value(
                        Matchers.contains(s.asha.membership.toString())));
    }

    /**
     * Review of #79: an edit of the voting set-up and the notice that freezes the roll are serialized.
     * The notice waits for the edit in progress and then freezes the edited pool.
     */
    @Test
    void aNoticeWaitsForAVotingEditInProgressAndFreezesIt() throws Exception {
        Society s = society();
        UUID meeting = meeting(s, "AGM");
        java.util.concurrent.CountDownLatch editing = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        UUID farahUser = inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT identity_id FROM society_membership WHERE id = ?", UUID.class, s.farah.membership));
        Thread edit = new Thread(() -> transactions.executeWithoutResult(status -> {
            liveQuorum.setVoting(s.id, farahUser, meeting, com.societix.governance.domain.VoterPool.ALL_RESIDENTS, null, 0);
            editing.countDown();
            try {
                release.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }));
        edit.start();
        assertThat(editing.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        Thread notice = new Thread(() -> mvc(() -> issueNotice(s, meeting)));
        notice.start();
        notice.join(1500);
        assertThat(notice.isAlive()).as("the notice waits for the edit in progress").isTrue();
        release.countDown();
        edit.join(10_000);
        notice.join(10_000);
        assertThat(notice.isAlive()).isFalse();
        quorum(s, meeting)
                .andExpect(jsonPath("$.voterPool").value("ALL_RESIDENTS"))
                .andExpect(jsonPath("$.totalWeight").value(4));
    }

    @Test
    void twoFirstWritesOfTheVotingPolicyGiveTheSecondAStaleVersion() throws Exception {
        Society s = society();
        java.util.concurrent.CountDownLatch writing = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        UUID farahUser = inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT identity_id FROM society_membership WHERE id = ?", UUID.class, s.farah.membership));
        Thread first = new Thread(() -> transactions.executeWithoutResult(status -> {
            liveQuorum.setPolicy(s.id, farahUser, com.societix.governance.domain.VoteWeighting.PER_RESIDENT, 0);
            writing.countDown();
            try {
                release.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }));
        first.start();
        assertThat(writing.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        java.util.concurrent.atomic.AtomicReference<org.springframework.test.web.servlet.MvcResult> second =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread secondWrite = new Thread(() -> mvc(() -> second.set(mvc.perform(put("/api/v1/governance/voting-policy")
                        .with(s.farah.token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"voteWeighting\":\"PER_FLAT\",\"expectedVersion\":0}"))
                .andReturn())));
        secondWrite.start();
        secondWrite.join(1500);
        release.countDown();
        first.join(10_000);
        secondWrite.join(10_000);
        assertThat(secondWrite.isAlive()).isFalse();
        assertThat(second.get().getResponse().getStatus()).isEqualTo(409);
        assertThat(jsonMapper.readTree(second.get().getResponse().getContentAsString()).get("code").stringValue())
                .isEqualTo("SOC-409-STALE-VERSION");
        mvc.perform(get("/api/v1/governance/voting-policy").with(s.farah.token))
                .andExpect(jsonPath("$.voteWeighting").value("PER_RESIDENT"))
                .andExpect(jsonPath("$.version").value(1));
    }

    /**
     * A meeting noticed before V48, as V47 left it: a notice, no voting set-up and no roll. The weighting
     * changes and a member is suspended after the notice; no read freezes the roll with the notice's date.
     * The Secretary freezes it explicitly, from the data as they are then, dated the day it is frozen.
     */
    @Test
    void aMeetingNoticedBeforeLiveQuorumNeedsTheSecretaryToFreezeItsRollWithTodaysRecordDate() throws Exception {
        Society s = society();
        UUID meeting = meeting(s, "AGM");
        UUID farahUser = inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT identity_id FROM society_membership WHERE id = ?", UUID.class, s.farah.membership));
        Instant issuedAt = Instant.now().minus(Duration.ofDays(10)).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        inTenant(s.id, () -> jdbc.update("""
                INSERT INTO governance_meeting_notice (id, tenant_id, meeting_id, title, body, required_notice_days,
                    recipient_count, issued_by, issued_at)
                VALUES (?, ?, ?, 'Notice', 'Notice body', 14, 6, ?, ?)
                """, UUID.randomUUID(), s.id, meeting, farahUser, java.sql.Timestamp.from(issuedAt)));

        setVoting(s, meeting, "ALL_RESIDENTS", null, 0).andExpect(status().isConflict());
        // After the notice and before anyone reads the quorum: the weighting changes and Chitra is suspended.
        mvc.perform(put("/api/v1/governance/voting-policy").with(s.farah.token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"voteWeighting\":\"PER_RESIDENT\",\"expectedVersion\":0}"))
                .andExpect(status().isOk());
        inTenant(s.id, () -> jdbc.update(
                "UPDATE society_membership SET status = 'SUSPENDED' WHERE id = ?", s.chitra.membership));

        for (ResultActions refused : List.of(
                mvc.perform(get("/api/v1/meetings/{id}/quorum", meeting).with(s.farah.token)),
                mvc.perform(get("/api/v1/meetings/{id}/voter-roll", meeting).with(s.farah.token)),
                checkIn(s, meeting, s.asha))) {
            refused.andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("SOC-409-GOVERNANCE"))
                    .andExpect(jsonPath("$.detail").value(Matchers.containsString("must freeze the roll")));
        }
        voting(s, meeting)
                .andExpect(jsonPath("$.rollFrozen").value(false))
                .andExpect(jsonPath("$.rollFreezeRequired").value(true));
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                        "SELECT count(*) FROM governance_voter_roll WHERE meeting_id = ?", Integer.class, meeting)))
                .isZero();
        mvc.perform(post("/api/v1/meetings/{id}/voter-roll/freeze", meeting).with(s.asha.token))
                .andExpect(status().isForbidden());

        String today = java.time.LocalDate.now(java.time.ZoneId.of(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT timezone FROM society WHERE id = ?", String.class, s.id)))).toString();
        Instant beforeFreeze = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        mvc.perform(post("/api/v1/meetings/{id}/voter-roll/freeze", meeting).with(s.farah.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.voterPool").value("ALL_OWNERS"))
                .andExpect(jsonPath("$.voteWeighting").value("PER_RESIDENT"))
                .andExpect(jsonPath("$.recordDate").value(today))
                .andExpect(jsonPath("$.frozenAfterNotice").value(true))
                // Asha, Bhavesh and Farah; Chitra is suspended.
                .andExpect(jsonPath("$.totalWeight").value(3))
                .andExpect(jsonPath("$.quorumRequired").value(2));
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                        "SELECT frozen_by FROM governance_voter_roll WHERE meeting_id = ?", UUID.class, meeting)))
                .isEqualTo(farahUser);
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                        "SELECT frozen_at FROM governance_voter_roll WHERE meeting_id = ?", java.sql.Timestamp.class, meeting))
                        .toInstant())
                .isAfterOrEqualTo(beforeFreeze);
        mvc.perform(post("/api/v1/meetings/{id}/voter-roll/freeze", meeting).with(s.farah.token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-GOVERNANCE"));

        checkIn(s, meeting, s.chitra).andExpect(status().isConflict());
        checkIn(s, meeting, s.asha).andExpect(status().isOk()).andExpect(jsonPath("$.presentWeight").value(1));
        checkIn(s, meeting, s.bhavesh).andExpect(status().isOk()).andExpect(jsonPath("$.quorumMet").value(true));
        quorum(s, meeting)
                .andExpect(jsonPath("$.recordDate").value(today))
                .andExpect(jsonPath("$.frozenAfterNotice").value(true))
                .andExpect(jsonPath("$.presentWeight").value(2));
        voting(s, meeting)
                .andExpect(jsonPath("$.rollFrozen").value(true))
                .andExpect(jsonPath("$.rollFreezeRequired").value(false));
        setVoting(s, meeting, "ALL_RESIDENTS", null, 0).andExpect(status().isConflict());
    }

    @Test
    void aRollFrozenAtTheNoticeIsNotFrozenAfterItAndCannotBeFrozenAgain() throws Exception {
        Society s = society();
        UUID meeting = meeting(s, "AGM");
        mvc.perform(post("/api/v1/meetings/{id}/voter-roll/freeze", meeting).with(s.farah.token))
                .andExpect(status().isConflict());
        issueNotice(s, meeting);
        quorum(s, meeting).andExpect(jsonPath("$.frozenAfterNotice").value(false));
        mvc.perform(post("/api/v1/meetings/{id}/voter-roll/freeze", meeting).with(s.farah.token))
                .andExpect(status().isConflict());
    }

    private UUID unitId(UUID society, String label) {
        return inTenant(society, () -> jdbc.queryForObject(
                "SELECT id FROM society_unit WHERE unit_label = ?", UUID.class, label));
    }

    @Test
    void aFrozenRollCannotBeChanged() throws Exception {
        Society s = society();
        UUID meeting = meeting(s, "AGM");
        issueNotice(s, meeting);
        assertThat(inTenant(s.id, () -> {
            try {
                jdbc.update("DELETE FROM governance_voter_roll_entry WHERE meeting_id = ?", meeting);
                return "deleted";
            } catch (org.springframework.dao.DataAccessException refused) {
                return "refused";
            }
        })).isEqualTo("refused");
    }

    private Society society() {
        UUID id = societies.onboard(new CreateSocietyRequest("Quorum " + UUID.randomUUID(), "1 Test Road, Pune", "MH")).getId();
        Member farah = member(id, "+919800000006", proposed("D-404", UnitRelationship.OWNER), Role.SECRETARY);
        Member asha = member(id, "+919800000001", proposed("A-101", UnitRelationship.OWNER), Role.OWNER);
        Member bhavesh = member(id, "+919800000002", existing(id, "A-101", UnitRelationship.OWNER), Role.OWNER);
        Member chitra = member(id, "+919800000003", proposed("B-202", UnitRelationship.OWNER), Role.OWNER);
        Member dev = member(id, "+919800000004", existing(id, "B-202", UnitRelationship.TENANT), Role.TENANT);
        Member esha = member(id, "+919800000005", proposed("C-303", UnitRelationship.TENANT), Role.TENANT);
        mvc(() -> mvc.perform(put("/api/v1/governance/notice-policy").with(farah.token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"minimumNoticeDays\":14,\"confirmed\":true}"))
                .andExpect(status().isOk()));
        return new Society(id, asha, bhavesh, chitra, dev, esha, farah);
    }

    private Member member(UUID society, String phone, UnitApplicationRequest unit, Role role) {
        String uid = "quorum-" + UUID.randomUUID();
        MembershipResponse requested = memberships.requestMembership(uid, phone, society, MembershipType.RESIDENT, unit,
                "Quorum Member", null);
        long version = memberships.approve(society, requested.membershipId(), Set.of(role), "platform-admin")
                .authorizationVersion();
        UUID identity = jdbc.queryForObject("SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, uid);
        RequestPostProcessor token = jwt().jwt(jwt -> jwt.subject(uid)
                        .claim("userId", identity.toString()).claim("tenantId", society.toString())
                        .claim("authorizationVersion", version).claim("membershipAuthorizationVersion", version)
                        .claim("roles", List.of(role.name())))
                .authorities(new SimpleGrantedAuthority(role.authority()));
        return new Member(requested.membershipId(), token);
    }

    private static UnitApplicationRequest proposed(String label, UnitRelationship relationship) {
        return new UnitApplicationRequest(null, new ProposedUnitDetails(label, "A", "1", BigDecimal.valueOf(800)), relationship);
    }

    private UnitApplicationRequest existing(UUID society, String label, UnitRelationship relationship) {
        UUID unit = inTenant(society, () -> jdbc.queryForObject(
                "SELECT id FROM society_unit WHERE unit_label = ?", UUID.class, label));
        return new UnitApplicationRequest(unit, null, relationship);
    }

    private UUID meeting(Society s, String type) throws Exception {
        String body = """
                {"type":"%s","title":"Meeting","agenda":"1. Accounts","venue":"Clubhouse","scheduledAt":"%s"}
                """.formatted(type, Instant.now().plus(Duration.ofDays(20)));
        JsonNode created = jsonMapper.readTree(mvc.perform(post("/api/v1/meetings").with(s.farah.token)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        return UUID.fromString(created.get("id").stringValue());
    }

    private void issueNotice(Society s, UUID meeting) throws Exception {
        mvc.perform(post("/api/v1/meetings/{id}/notices", meeting).with(s.farah.token)).andExpect(status().isCreated());
    }

    private ResultActions voting(Society s, UUID meeting) throws Exception {
        return mvc.perform(get("/api/v1/meetings/{id}/voting", meeting).with(s.farah.token)).andExpect(status().isOk());
    }

    private ResultActions setVoting(Society s, UUID meeting, String pool, Integer quorum, long version) throws Exception {
        String quorumField = quorum == null ? "" : ",\"quorumRequired\":" + quorum;
        return mvc.perform(put("/api/v1/meetings/{id}/voting", meeting).with(s.farah.token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"voterPool\":\"" + pool + "\"" + quorumField + ",\"expectedVersion\":" + version + "}"));
    }

    private ResultActions quorum(Society s, UUID meeting) throws Exception {
        return mvc.perform(get("/api/v1/meetings/{id}/quorum", meeting).with(s.farah.token)).andExpect(status().isOk());
    }

    private ResultActions checkIn(Society s, UUID meeting, Member member) throws Exception {
        return mvc.perform(put("/api/v1/meetings/{id}/attendance/{m}", meeting, member.membership).with(s.farah.token));
    }

    private interface Work {
        void run() throws Exception;
    }

    private static void mvc(Work work) {
        try {
            work.run();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private <T> T inTenant(UUID society, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }
}
