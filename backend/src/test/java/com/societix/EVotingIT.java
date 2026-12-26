package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.governance.domain.BallotCrypto;
import com.societix.platform.identity.api.AddUnitOwnerRequest;
import com.societix.platform.identity.api.MembershipResponse;
import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.domain.MembershipType;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.UnitRelationship;
import com.societix.platform.identity.internal.FirebaseClaimsClient;
import com.societix.platform.identity.internal.MembershipService;
import com.societix.platform.identity.internal.UnitAdministrationService;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-162 secret, verifiable e-voting against the frozen voter roll of SOC-161.
 *
 * <p>The society: A-101 owned by Asha (first) and Bhavesh (added later), B-202 owned by Chitra with Dev
 * renting a room there, C-303 owned by Asha too and rented by Esha, D-404 owned by Farah, the Secretary,
 * and E-505 rented by Gita, a committee member who owns nothing. With one vote per flat the roll has
 * four lines: Asha for A-101 and C-303, Chitra for B-202 and Farah for D-404.
 *
 * <p>Acceptance criteria:
 * <ul>
 *   <li>an eligible owner casts exactly one weighted vote per unit:
 *       {@link #eligibleOwnersCastOneWeightedVotePerUnitAndTheTallyVerifiesFromTheCommitments()}</li>
 *   <li>the tally is verifiable without revealing individual votes: the same test, and
 *       {@link #storedDataCannotLinkAVoterToAChoice()}</li>
 *   <li>duplicate or ineligible votes are rejected and logged:
 *       {@link #aSecondVoteIsRejectedAndLoggedWithoutTheChoice()},
 *       {@link #onlyTheFrozenRollDecidesWhoVotesNeverRoles()}</li>
 *   <li>eligibility is checked against the frozen voter roll, never against roles: the last test, and
 *       {@link #votingNeedsAFrozenRollAndAnOpenWindow()}</li>
 *   <li>a ballot is admitted only for a membership still approved when it is written:
 *       {@link #aSuspensionCommittedDuringACastRefusesTheCast()},
 *       {@link #aSuspensionStartedDuringACastWaitsForTheCast()}</li>
 *   <li>a window that ends between the service's check and the insert is the documented refusal:
 *       {@link #aWindowEndingDuringACastIsTheDocumentedRefusalAndIsLogged()}</li>
 *   <li>pass rules, decided 2026-12-26: {@link #aSimpleMajorityPassesFailsOnATieAndLeavesAbstentionsOut()},
 *       {@link #aSpecialMajorityPassesAtExactlyItsFractionAndFailsJustUnder()},
 *       {@link #thePassRuleIsFrozenWithTheResolutionAndTheDatabaseChecksTheOutcome()},
 *       {@link #creatingABindingResolutionWithoutAPassRuleIsRefused()},
 *       {@link #aPassRuleOutOfBoundsIsTheDocumentedValidationResponse()},
 *       {@link #javaAndThePassRuleCheckAcceptTheSameRules()}; quorum, decided the same day:
 *       {@link #quorumNotMetFailsEvenWithAClearMajority()}, {@link #exactlyAtQuorumPasses()},
 *       {@link #abstentionsCountTowardTurnout()}; the formulas themselves in {@code PassRuleTest}</li>
 * </ul>
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class EVotingIT {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired SocietyOnboardingService societies;
    @Autowired MembershipService memberships;
    @Autowired UnitAdministrationService units;
    @Autowired JsonMapper jsonMapper;
    @Autowired Flyway flyway;
    @Autowired com.societix.platform.audit.AuditLog auditLog;

    @MockitoBean FirebaseClaimsClient firebaseClaims;

    @BeforeEach
    void firebaseIsConfigured() {
        Mockito.when(firebaseClaims.isConfigured()).thenReturn(true);
    }

    private record Member(UUID membership, UUID identity, RequestPostProcessor token) {}

    private record Society(UUID id, Member asha, Member bhavesh, Member chitra, Member dev, Member esha, Member farah,
                           Member gita) {}

    /** What the voter's device keeps: the nonce and the commitment. */
    private record Receipt(String nonce, String commitment) {}

    @Test
    void eligibleOwnersCastOneWeightedVotePerUnitAndTheTallyVerifiesFromTheCommitments() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        UUID resolution = resolution(s, meeting, Instant.now().plus(Duration.ofDays(1)));
        UUID a101 = unitId(s.id, "A-101");
        UUID c303 = unitId(s.id, "C-303");

        // Asha votes for two flats, so she names each one.
        cast(s.asha, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-RESOLUTION"));
        Receipt ashaA = receipt(resolution, 0);
        cast(s.asha, resolution, a101, 0, ashaA).andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/resolutions/" + resolution + "/participation/mine"))
                .andExpect(jsonPath("$.unitLabel").value("A-101"))
                .andExpect(jsonPath("$.weight").value(1))
                .andExpect(jsonPath("$.option").doesNotExist())
                .andExpect(jsonPath("$.commitment").doesNotExist());
        Receipt ashaC = receipt(resolution, 1);
        cast(s.asha, resolution, c303, 1, ashaC).andExpect(status().isCreated());
        Receipt chitra = receipt(resolution, 0);
        cast(s.chitra, resolution, null, 0, chitra).andExpect(status().isCreated());
        // The receipt finds the ballot while voting is open, with the option recorded and no proof yet.
        receiptOf(s.chitra, resolution, chitra).andExpect(status().isOk())
                .andExpect(jsonPath("$.option").value(0))
                .andExpect(jsonPath("$.tallied").value(false));
        mvc.perform(get("/api/v1/resolutions/{id}/tally", resolution).with(s.farah.token))
                .andExpect(status().isConflict());
        mvc.perform(get("/api/v1/resolutions/{id}/ballots", resolution).with(s.farah.token))
                .andExpect(status().isConflict());

        mvc.perform(get("/api/v1/resolutions/{id}/participation/mine", resolution).with(s.asha.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lines.length()").value(2))
                .andExpect(jsonPath("$.lines[*].voted").value(Matchers.contains(true, true)));
        Receipt farah = receipt(resolution, 0);
        cast(s.farah, resolution, null, 0, farah).andExpect(status().isCreated());
        mvc.perform(get("/api/v1/resolutions/{id}/participation", resolution).with(s.farah.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(4))
                .andExpect(jsonPath("$.items[0].option").doesNotExist())
                .andExpect(jsonPath("$.nextCursor").value(Matchers.nullValue()));

        // Everyone on the roll has voted, so the Secretary may close before the window ends.
        JsonNode tally = json(close(s, resolution, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.options[0].weight").value(3))
                .andExpect(jsonPath("$.options[1].weight").value(1))
                .andExpect(jsonPath("$.options[2].weight").value(0))
                .andExpect(jsonPath("$.rollWeight").value(4))
                .andExpect(jsonPath("$.ballotCount").value(4))
                .andExpect(jsonPath("$.participationCount").value(4))
                .andExpect(jsonPath("$.verification.verified").value(true)));

        // Anyone in the society recomputes the tally from the published ballots, as an auditor would.
        JsonNode ballots = json(mvc.perform(get("/api/v1/resolutions/{id}/ballots", resolution).with(s.dev.token))
                .andExpect(status().isOk()));
        List<BallotCrypto.Ballot> published = new ArrayList<>();
        int[] weights = new int[3];
        int[] counts = new int[3];
        for (JsonNode ballot : ballots.get("items")) {
            byte[] commitment = HEX.parseHex(ballot.get("commitment").stringValue());
            int option = ballot.get("option").intValue();
            byte[] nonce = HEX.parseHex(ballot.get("nonce").stringValue());
            assertThat(BallotCrypto.opens(commitment, resolution, option, nonce)).isTrue();
            published.add(new BallotCrypto.Ballot(commitment, option, ballot.get("weight").intValue(), nonce));
            weights[option] += ballot.get("weight").intValue();
            counts[option]++;
        }
        assertThat(published).hasSize(4);
        assertThat(published.stream().map(b -> HEX.formatHex(b.commitment())).toList())
                .containsExactlyInAnyOrder(ashaA.commitment, ashaC.commitment, chitra.commitment, farah.commitment)
                .isSorted();
        byte[] root = BallotCrypto.merkleRoot(BallotCrypto.leaves(BallotCrypto.sorted(published)));
        assertThat(HEX.formatHex(root)).isEqualTo(tally.get("merkleRoot").stringValue());
        byte[] digest = BallotCrypto.tallyDigest(resolution, root, 4, 4, 4, 4, 4, weights, counts);
        assertThat(HEX.formatHex(digest)).isEqualTo(tally.get("tallyDigest").stringValue());
        ByteBuffer prefix = ByteBuffer.wrap(digest, 0, 16);
        UUID operation = new UUID(prefix.getLong(), prefix.getLong());
        assertThat(tally.get("auditOperationId").stringValue()).isEqualTo(operation.toString());
        assertThat(inTenant(s.id, () -> jdbc.queryForObject("""
                SELECT count(*) FROM audit_log WHERE action = 'RESOLUTION_TALLIED' AND operation_id = ?
                  AND resource_type = 'governance_resolution' AND resource_id = ?
                """, Integer.class, operation, resolution))).isEqualTo(1);
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = 'VOTE_RECORDED' AND resource_id = ?", Integer.class,
                resolution))).isEqualTo(4);
        assertThat(inTenant(s.id, () -> auditLog.verify(s.id, auditLog.checkpoint(s.id).orElseThrow()).valid()))
                .as("the audit chain that pins the tally verifies")
                .isTrue();

        // Asha's receipt for C-303 proves her ballot is in the published root.
        JsonNode proof = json(receiptOf(s.asha, resolution, ashaC).andExpect(status().isOk())
                .andExpect(jsonPath("$.option").value(1))
                .andExpect(jsonPath("$.label").value("Against"))
                .andExpect(jsonPath("$.tallied").value(true)));
        List<BallotCrypto.ProofStep> steps = new ArrayList<>();
        proof.get("proof").forEach(step -> steps.add(new BallotCrypto.ProofStep(
                BallotCrypto.Side.valueOf(step.get("side").stringValue()), HEX.parseHex(step.get("hash").stringValue()))));
        byte[] leaf = BallotCrypto.leaf(HEX.parseHex(ashaC.commitment), 1, 1);
        assertThat(BallotCrypto.verifyProof(leaf, steps, root)).isTrue();
        receiptOf(s.asha, resolution, receipt(resolution, 1)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-BALLOT"));

        // A closed resolution takes no more ballots, and closing it again returns the same tally.
        cast(s.chitra, resolution, null, 1, receipt(resolution, 1)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-BALLOT"));
        close(s, resolution, 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.tallyDigest").value(tally.get("tallyDigest").stringValue()));
    }

    @Test
    void aSecondVoteIsRejectedAndLoggedWithoutTheChoice() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        cast(s.chitra, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isCreated());
        cast(s.chitra, resolution, null, 1, receipt(resolution, 1)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-BALLOT"));

        assertThat(participations(s, resolution)).isEqualTo(1);
        assertThat(ballotsAsOwner(resolution)).isEqualTo(1);
        mvc.perform(get("/api/v1/resolutions/{id}/rejections", resolution).with(s.farah.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].reason").value("ALREADY_VOTED"))
                .andExpect(jsonPath("$.items[0].membershipId").value(s.chitra.membership.toString()))
                .andExpect(jsonPath("$.items[0].identityId").value(s.chitra.identity.toString()))
                .andExpect(jsonPath("$.items[0].option").doesNotExist());
        assertThat(inTenant(s.id, () -> jdbc.queryForObject("""
                SELECT count(*) FROM audit_log WHERE action = 'VOTE_REJECTED' AND resource_id = ? AND actor_membership_id = ?
                """, Integer.class, resolution, s.chitra.membership))).isEqualTo(1);
        // A resident cannot read who voted or who was refused.
        mvc.perform(get("/api/v1/resolutions/{id}/rejections", resolution).with(s.chitra.token))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/resolutions/{id}/participation", resolution).with(s.chitra.token))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyTheFrozenRollDecidesWhoVotesNeverRoles() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        // Bhavesh holds the OWNER role and co-owns A-101, but Asha casts the flat's vote.
        cast(s.bhavesh, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SOC-403-FORBIDDEN-BALLOT"));
        // Tenants are not on an owners' roll.
        cast(s.dev, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isForbidden());
        cast(s.esha, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isForbidden());
        // Gita is on the committee but owns no flat: her role gives her no vote.
        cast(s.gita, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isForbidden());
        // Asha cannot vote for a flat she does not cast the vote of.
        UUID b202 = unitId(s.id, "B-202");
        cast(s.asha, resolution, b202, 0, receipt(resolution, 0)).andExpect(status().isForbidden());
        // A token for this society whose identity has no membership here.
        UUID stranger = memberOf(otherSociety()).identity;
        RequestPostProcessor strangerToken = jwt().jwt(jwt -> jwt.subject("e-voting-stranger")
                        .claim("userId", stranger.toString()).claim("tenantId", s.id.toString())
                        .claim("roles", List.of(Role.OWNER.name())))
                .authorities(new SimpleGrantedAuthority(Role.OWNER.authority()));
        mvc.perform(post("/api/v1/resolutions/{id}/ballots", resolution).with(strangerToken)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(ballotBody(null, 0, receipt(resolution, 0))))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isIn(401, 403));

        assertThat(participations(s, resolution)).isZero();
        assertThat(ballotsAsOwner(resolution)).isZero();
        JsonNode rejected = json(mvc.perform(get("/api/v1/resolutions/{id}/rejections", resolution).with(s.farah.token))
                .andExpect(status().isOk()));
        List<String> reasons = new ArrayList<>();
        rejected.get("items").forEach(item -> reasons.add(item.get("reason").stringValue()));
        assertThat(reasons).contains("NOT_ON_ROLL", "NOT_ON_ROLL", "NOT_ON_ROLL", "NOT_ON_ROLL", "NOT_ON_ROLL");
        assertThat(rejected.get("items").get(4).get("requestedUnitId").stringValue()).isEqualTo(b202.toString());

        // The rightful voter for each flat still votes.
        cast(s.asha, resolution, unitId(s.id, "A-101"), 2, receipt(resolution, 2)).andExpect(status().isCreated());
    }

    @Test
    void votingNeedsAFrozenRollAndAnOpenWindow() throws Exception {
        Society s = society();
        UUID unnoticed = meeting(s);
        createResolution(s, unnoticed, null, Instant.now().plus(Duration.ofDays(1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-RESOLUTION"));

        UUID meeting = noticedMeeting(s);
        UUID later = id(createResolution(s, meeting, Instant.now().plus(Duration.ofHours(1)),
                Instant.now().plus(Duration.ofDays(1))).andExpect(status().isCreated()));
        cast(s.chitra, later, null, 0, receipt(later, 0)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-BALLOT"));

        Instant closesAt = Instant.now().plus(Duration.ofSeconds(3));
        UUID brief = id(createResolution(s, meeting, null, closesAt).andExpect(status().isCreated()));
        cast(s.chitra, brief, null, 1, receipt(brief, 1)).andExpect(status().isCreated());
        close(s, brief, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-RESOLUTION"));
        close(s, brief, 7).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        Thread.sleep(Math.max(0, Duration.between(Instant.now(), closesAt).toMillis() + 200));
        cast(s.farah, brief, null, 0, receipt(brief, 0)).andExpect(status().isConflict());
        close(s, brief, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.ballotCount").value(1))
                .andExpect(jsonPath("$.rollWeight").value(4))
                .andExpect(jsonPath("$.options[1].weight").value(1))
                .andExpect(jsonPath("$.verification.verified").value(true));
        JsonNode rejected = json(mvc.perform(get("/api/v1/resolutions/{id}/rejections", later).with(s.farah.token)));
        assertThat(rejected.get("items").get(0).get("reason").stringValue()).isEqualTo("VOTING_NOT_OPEN");
        // A resident cannot put or close a resolution.
        createResolution(s.chitra, meeting, null, Instant.now().plus(Duration.ofDays(1))).andExpect(status().isForbidden());
    }

    @Test
    void aMalformedBallotIsRefusedBeforeAnythingIsWritten() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        Receipt forOne = receipt(resolution, 1);
        cast(s.chitra, resolution, null, 0, forOne).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-RESOLUTION"));
        cast(s.chitra, resolution, null, 3, receipt(resolution, 3)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/resolutions/{id}/ballots", resolution).with(s.chitra.token)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"option\":0,\"nonce\":\"00\",\"commitment\":\"00\"}"))
                .andExpect(status().isBadRequest());
        assertThat(participations(s, resolution)).isZero();
        cast(s.chitra, resolution, null, 1, forOne).andExpect(status().isCreated());
    }

    @Test
    void twoCastsRacingForOneFlatGiveExactlyOneBallot() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        int racers = 6;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(racers);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int index = 0; index < racers; index++) {
                int option = index % 3;
                Callable<Integer> racer = () -> {
                    start.await();
                    return cast(s.chitra, resolution, null, option, receipt(resolution, option))
                            .andReturn().getResponse().getStatus();
                };
                results.add(pool.submit(racer));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
            assertThat(statuses).filteredOn(code -> code == 201).hasSize(1);
            assertThat(statuses).filteredOn(code -> code == 409).hasSize(racers - 1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(participations(s, resolution)).isEqualTo(1);
        assertThat(ballotsAsOwner(resolution)).isEqualTo(1);
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_ballot_rejection WHERE resolution_id = ? AND reason = 'ALREADY_VOTED'",
                Integer.class, resolution))).isEqualTo(racers - 1);
    }

    /**
     * The suspension has changed the row but not committed when the cast starts, so the cast's first,
     * unlocked lookup still reads the membership as approved. The suspension commits before the cast
     * writes anything: the cast must see it and be refused, never admit a ballot for a suspended member.
     */
    @Test
    void aSuspensionCommittedDuringACastRefusesTheCast() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch suspended = new CountDownLatch(1);
        Held suspension = null;
        try {
            suspension = heldTransaction(pool, s.id, () -> {
                memberships.setSuspended(s.id, s.chitra.membership, true);
                suspended.countDown();
            });
            assertThat(suspended.await(10, TimeUnit.SECONDS)).isTrue();
            Future<MvcResult> cast = pool.submit(() -> cast(s.chitra, resolution, null, 0, receipt(resolution, 0))
                    .andReturn());
            awaitBlockedBy(suspension.pid());
            suspension.release().countDown();
            suspension.done().get(10, TimeUnit.SECONDS);
            MvcResult refused = cast.get(10, TimeUnit.SECONDS);
            assertThat(refused.getResponse().getStatus()).isEqualTo(403);
            assertThat(jsonMapper.readTree(refused.getResponse().getContentAsString()).get("code").stringValue())
                    .isEqualTo("SOC-403-FORBIDDEN-BALLOT");
        } finally {
            if (suspension != null) {
                suspension.release().countDown();
            }
            pool.shutdownNow();
        }
        assertThat(participations(s, resolution)).isZero();
        assertThat(ballotsAsOwner(resolution)).isZero();
        assertThat(rejectionReasons(s, resolution)).containsExactly("NOT_A_MEMBER");
        assertThat(rejectedAudits(s, resolution)).isEqualTo(1);
    }

    /**
     * A suspension that starts once the cast holds its share lock on the membership waits for the cast to
     * commit (the vote was cast by an approved member), and the two never deadlock.
     */
    @Test
    void aSuspensionStartedDuringACastWaitsForTheCast() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        ExecutorService pool = Executors.newFixedThreadPool(3);
        Held pause = null;
        Held suspension = null;
        try {
            // Pauses the cast after it has locked the society row and before it gets the membership row.
            pause = heldTransaction(pool, s.id, () -> jdbc.queryForList(
                    "SELECT id FROM society_membership WHERE id = ? FOR UPDATE", UUID.class, s.chitra.membership));
            Future<MvcResult> cast = pool.submit(() -> cast(s.chitra, resolution, null, 0, receipt(resolution, 0))
                    .andReturn());
            awaitBlockedBy(pause.pid());
            suspension = heldTransaction(pool, s.id, () -> memberships.setSuspended(s.id, s.chitra.membership, true));
            int waiting = suspension.pid();
            awaitWaiting(waiting);
            assertThat(jdbc.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, pause.pid(), waiting))
                    .as("the suspension waits for the cast, not for the pause").isFalse();
            pause.release().countDown();
            // The suspension stays uncommitted until the cast's answer (and its Location, read as the voter) is in.
            assertThat(cast.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(201);
            suspension.release().countDown();
            suspension.done().get(10, TimeUnit.SECONDS);
        } finally {
            if (pause != null) {
                pause.release().countDown();
            }
            if (suspension != null) {
                suspension.release().countDown();
            }
            pool.shutdownNow();
        }
        assertThat(participations(s, resolution)).isEqualTo(1);
        assertThat(ballotsAsOwner(resolution)).isEqualTo(1);
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT status FROM society_membership WHERE id = ?", String.class, s.chitra.membership)))
                .isEqualTo("SUSPENDED");
    }

    /**
     * The cast passes the service's window check, then waits on the membership row while the window ends.
     * The database's own window check refuses the insert; the answer is the documented 409 and the refusal
     * is logged like any other, instead of escaping as a database error.
     */
    @Test
    void aWindowEndingDuringACastIsTheDocumentedRefusalAndIsLogged() throws Exception {
        Society s = society();
        Instant closesAt = Instant.now().plus(Duration.ofSeconds(2));
        UUID resolution = resolution(s, noticedMeeting(s), closesAt);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Held pause = null;
        try {
            pause = heldTransaction(pool, s.id, () -> jdbc.queryForList(
                    "SELECT id FROM society_membership WHERE id = ? FOR UPDATE", UUID.class, s.chitra.membership));
            Future<MvcResult> cast = pool.submit(() -> cast(s.chitra, resolution, null, 0, receipt(resolution, 0))
                    .andReturn());
            // Blocked here means it is past the service's window check, which it passed before closesAt.
            awaitBlockedBy(pause.pid());
            Thread.sleep(Math.max(0, Duration.between(Instant.now(), closesAt).toMillis() + 300));
            pause.release().countDown();
            MvcResult refused = cast.get(10, TimeUnit.SECONDS);
            assertThat(refused.getResponse().getStatus()).isEqualTo(409);
            assertThat(jsonMapper.readTree(refused.getResponse().getContentAsString()).get("code").stringValue())
                    .isEqualTo("SOC-409-INVALID-TRANSITION-BALLOT");
        } finally {
            if (pause != null) {
                pause.release().countDown();
            }
            pool.shutdownNow();
        }
        assertThat(participations(s, resolution)).isZero();
        assertThat(ballotsAsOwner(resolution)).isZero();
        assertThat(rejectionReasons(s, resolution)).containsExactly("VOTING_NOT_OPEN");
        assertThat(rejectedAudits(s, resolution)).isEqualTo(1);
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT membership_id FROM governance_ballot_rejection WHERE resolution_id = ?", UUID.class, resolution)))
                .isEqualTo(s.chitra.membership);
    }

    @Test
    void aRetriedCastIsReplayedAndKeepsNoChoiceInItsIdempotencyRecord() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        String key = UUID.randomUUID().toString();
        Receipt ballot = receipt(resolution, 2);
        cast(s.farah, resolution, null, 2, ballot, key).andExpect(status().isCreated());
        cast(s.farah, resolution, null, 2, ballot, key).andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        assertThat(participations(s, resolution)).isEqualTo(1);
        assertThat(ballotsAsOwner(resolution)).isEqualTo(1);

        String sharedKey = UUID.randomUUID().toString();
        cast(s.asha, resolution, unitId(s.id, "A-101"), 0, receipt(resolution, 0), sharedKey).andExpect(status().isCreated());
        cast(s.asha, resolution, unitId(s.id, "C-303"), 0, receipt(resolution, 0), sharedKey)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));

        String stored = inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT response_body::text FROM idempotency_record WHERE idempotency_key = ?", String.class, key));
        assertThat(stored).doesNotContain("option", ballot.commitment, ballot.nonce);
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM idempotency_record WHERE response_body::text LIKE ?", Integer.class,
                "%" + ballot.commitment + "%"))).isZero();
    }

    @Test
    void storedDataCannotLinkAVoterToAChoice() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        cast(s.chitra, resolution, null, 1, receipt(resolution, 1)).andExpect(status().isCreated());
        JdbcTemplate owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());

        // No table holds a choice or a commitment next to anything that names or dates a voter.
        List<String> linking = owner.queryForList("""
                SELECT DISTINCT c.table_name FROM information_schema.columns c
                WHERE c.table_schema = 'public' AND c.table_name LIKE 'governance\\_%'
                  AND c.column_name IN ('option_index', 'commitment', 'nonce')
                  AND EXISTS (SELECT 1 FROM information_schema.columns other
                              WHERE other.table_schema = 'public' AND other.table_name = c.table_name
                                AND (other.column_name IN ('id', 'membership_id', 'identity_id', 'unit_id', 'roll_entry_id',
                                                           'participation_id', 'created_by', 'actor_membership_id')
                                     OR other.data_type LIKE 'timestamp%'))
                """, String.class);
        assertThat(linking).isEmpty();
        assertThat(owner.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'governance_ballot' ORDER BY ordinal_position
                """, String.class))
                .containsExactly("tenant_id", "resolution_id", "commitment", "option_index", "weight", "nonce");
        // No key leads from a ballot to a voter, and no view reads the ballot box.
        assertThat(owner.queryForObject("""
                SELECT count(*) FROM pg_constraint
                WHERE contype = 'f' AND conrelid = 'governance_ballot'::regclass
                  AND confrelid <> 'governance_resolution'::regclass AND confrelid <> 'society'::regclass
                """, Integer.class)).isZero();
        assertThat(owner.queryForObject("""
                SELECT count(*) FROM information_schema.view_table_usage
                WHERE table_schema = 'public' AND table_name = 'governance_ballot'
                """, Integer.class)).isZero();
        // The runtime role can write the box but not read it, so not its insertion order or transaction ids either.
        assertThat(owner.queryForObject("""
                SELECT has_table_privilege('societix_app', 'governance_ballot', 'SELECT')
                    OR has_column_privilege('societix_app', 'governance_ballot', 'option_index', 'SELECT')
                    OR has_table_privilege('societix_app', 'governance_ballot', 'UPDATE')
                    OR has_table_privilege('societix_app', 'governance_ballot', 'DELETE')
                """, Boolean.class)).isFalse();
        for (String query : List.of("SELECT option_index FROM governance_ballot", "SELECT xmin, ctid FROM governance_ballot",
                "SELECT count(*) FROM governance_ballot")) {
            assertThatThrownBy(() -> inTenant(s.id, () -> jdbc.queryForList(query)))
                    .as(query).isInstanceOf(DataAccessException.class).hasStackTraceContaining("permission denied");
        }
        // The only ways in give nothing of an open resolution but one ballot by its commitment.
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_published_ballots(?, NULL, NULL)", Integer.class, resolution))).isZero();
        // What was recorded about Chitra's vote names no choice.
        assertThat(inTenant(s.id, () -> jdbc.queryForMap(
                "SELECT * FROM governance_ballot_participation WHERE resolution_id = ?", resolution)))
                .doesNotContainKeys("option_index", "commitment", "nonce");
    }

    @Test
    void anotherSocietyCannotSeeOrCastOnAResolution() throws Exception {
        Society s = society();
        UUID resolution = resolution(s, noticedMeeting(s), Instant.now().plus(Duration.ofDays(1)));
        cast(s.chitra, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isCreated());
        Member outsider = memberOf(otherSociety());

        mvc.perform(get("/api/v1/resolutions/{id}", resolution).with(outsider.token)).andExpect(status().isNotFound());
        cast(outsider, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/resolutions/{id}/participation", resolution).with(outsider.token))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/resolutions/{id}/close", resolution).with(outsider.token)
                        .header("Idempotency-Key", UUID.randomUUID().toString()).header("If-Match", "0"))
                .andExpect(status().isNotFound());

        UUID other = otherSociety();
        for (String table : List.of("governance_resolution", "governance_ballot_participation",
                "governance_resolution_tally", "governance_ballot_rejection")) {
            assertThat(inTenant(other, () -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)))
                    .as("%s from another society", table).isZero();
            Integer unbound = transactions.execute(status -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class));
            assertThat(unbound).as("%s with no society bound", table).isZero();
        }
        assertThat(inTenant(other, () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_ballot_receipt(?, ?)", Integer.class, resolution,
                HEX.parseHex(receipt(resolution, 0).commitment)))).isZero();
        Receipt forged = receipt(resolution, 0);
        assertThatThrownBy(() -> inTenant(other, () -> jdbc.update("""
                INSERT INTO governance_ballot (tenant_id, resolution_id, commitment, option_index, weight, nonce)
                VALUES (?, ?, ?, 0, 1, ?)
                """, s.id, resolution, HEX.parseHex(forged.commitment), HEX.parseHex(forged.nonce))))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void theDatabaseKeepsTheBallotBoxAppendOnlyBalancedAndHonest() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        UUID resolution = resolution(s, meeting, Instant.now().plus(Duration.ofDays(1)));
        Receipt chitra = receipt(resolution, 0);
        cast(s.chitra, resolution, null, 0, chitra).andExpect(status().isCreated());
        JdbcTemplate owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        TransactionTemplate ownerTransactions = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(flyway.getConfiguration().getDataSource()));

        for (String table : List.of("governance_resolution", "governance_ballot_participation", "governance_ballot",
                "governance_resolution_tally", "governance_ballot_rejection")) {
            assertThat(owner.queryForObject("SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE oid = ?::regclass",
                    Boolean.class, table)).as("forced RLS on %s", table).isTrue();
            assertThat(owner.queryForObject("SELECT has_table_privilege('societix_app', ?, 'DELETE')", Boolean.class, table))
                    .as("no DELETE on %s", table).isFalse();
        }
        assertThat(owner.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'audit_log_action_check'", String.class))
                .contains("RESOLUTION_OPENED", "VOTE_REJECTED", "RESOLUTION_TALLIED", "VOTE_RECORDED", "LEDGER_POSTED",
                        "SOCIETY_SETTING_CHANGED", "COMMITTEE_DELEGATION_GRANTED");

        // Even the owner cannot change a choice, delete a vote or rewrite a resolution.
        for (String change : List.of(
                "UPDATE governance_ballot SET option_index = 1 WHERE resolution_id = ?",
                "DELETE FROM governance_ballot WHERE resolution_id = ?",
                "DELETE FROM governance_ballot_participation WHERE resolution_id = ?",
                "UPDATE governance_resolution SET title = 'Changed' WHERE id = ?",
                "DELETE FROM governance_resolution WHERE id = ?")) {
            assertThatThrownBy(() -> owner.update(change, resolution)).as(change).isInstanceOf(DataAccessException.class);
        }
        // A ballot whose commitment does not open to its choice is refused.
        Receipt other = receipt(resolution, 0);
        assertThatThrownBy(() -> owner.update("""
                INSERT INTO governance_ballot (tenant_id, resolution_id, commitment, option_index, weight, nonce)
                VALUES (?, ?, ?, 1, 1, ?)
                """, s.id, resolution, HEX.parseHex(other.commitment), HEX.parseHex(other.nonce)))
                .hasMessageContaining("governance_ballot_commitment_opens");
        // A ballot without a voter, or a voter without a ballot, cannot commit.
        assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> owner.update("""
                INSERT INTO governance_ballot (tenant_id, resolution_id, commitment, option_index, weight, nonce)
                VALUES (?, ?, ?, 0, 1, ?)
                """, s.id, resolution, HEX.parseHex(other.commitment), HEX.parseHex(other.nonce))))
                .hasStackTraceContaining("every ballot needs one participation");
        UUID farahLine = owner.queryForObject("""
                SELECT id FROM governance_voter_roll_entry WHERE tenant_id = ? AND meeting_id = ? AND membership_id = ?
                """, UUID.class, s.id, meeting, s.farah.membership);
        UUID d404 = unitId(s.id, "D-404");
        assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> owner.update("""
                INSERT INTO governance_ballot_participation (id, tenant_id, resolution_id, roll_entry_id, membership_id,
                    unit_id, weight, cast_at)
                VALUES (?, ?, ?, ?, ?, ?, 1, now())
                """, UUID.randomUUID(), s.id, resolution, farahLine, s.farah.membership, d404)))
                .hasStackTraceContaining("every ballot needs one participation");
        // A participation must match its roll line.
        assertThatThrownBy(() -> owner.update("""
                INSERT INTO governance_ballot_participation (id, tenant_id, resolution_id, roll_entry_id, membership_id,
                    unit_id, weight, cast_at)
                VALUES (?, ?, ?, ?, ?, ?, 1, now())
                """, UUID.randomUUID(), s.id, resolution, farahLine, s.chitra.membership, d404))
                .hasMessageContaining("frozen voter roll");
        // No tally while open; once closed, a tally is written once and never changed.
        assertThatThrownBy(() -> owner.update("""
                INSERT INTO governance_resolution_tally (tenant_id, resolution_id, roll_weight, ballot_count, ballot_weight,
                    participation_count, participation_weight, option_weights, option_ballots, merkle_root, tally_digest,
                    audit_operation_id, tallied_by)
                VALUES (?, ?, 4, 1, 1, 1, 1, '[1,0,0]', '[1,0,0]', ?, ?, ?, ?)
                """, s.id, resolution, new byte[32], new byte[32], UUID.randomUUID(), UUID.randomUUID()))
                .hasMessageContaining("only once it is closed");
        cast(s.bhavesh, resolution, null, 1, receipt(resolution, 1)).andExpect(status().isForbidden());
        cast(s.asha, resolution, unitId(s.id, "A-101"), 1, receipt(resolution, 1)).andExpect(status().isCreated());
        cast(s.asha, resolution, unitId(s.id, "C-303"), 1, receipt(resolution, 1)).andExpect(status().isCreated());
        cast(s.farah, resolution, null, 1, receipt(resolution, 1)).andExpect(status().isCreated());
        close(s, resolution, 0).andExpect(status().isOk());
        for (String change : List.of(
                "UPDATE governance_resolution_tally SET ballot_count = 0 WHERE resolution_id = ?",
                "DELETE FROM governance_resolution_tally WHERE resolution_id = ?",
                "UPDATE governance_ballot_rejection SET reason = 'NOT_A_MEMBER' WHERE resolution_id = ?")) {
            assertThatThrownBy(() -> owner.update(change, resolution)).as(change).isInstanceOf(DataAccessException.class);
        }
        assertThatThrownBy(() -> owner.update("""
                INSERT INTO governance_ballot (tenant_id, resolution_id, commitment, option_index, weight, nonce)
                VALUES (?, ?, ?, 0, 1, ?)
                """, s.id, resolution, HEX.parseHex(other.commitment), HEX.parseHex(other.nonce)))
                .hasMessageContaining("not open for voting");
    }

    @Test
    void aSimpleMajorityPassesFailsOnATieAndLeavesAbstentionsOut() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        String simple = "{\"type\":\"SIMPLE_MAJORITY\"}";

        UUID passes = id(motion(s, meeting, simple).andExpect(status().isCreated())
                .andExpect(jsonPath("$.passRule.type").value("SIMPLE_MAJORITY"))
                .andExpect(jsonPath("$.passRule.base").value("VOTES_CAST"))
                .andExpect(jsonPath("$.passRule.numerator").value(Matchers.nullValue())));
        // For 2, against 1, abstain 1: the abstention is not a vote cast.
        voteEveryLine(s, passes, 0, 2, 0, 1);
        close(s, passes, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.passRule.type").value("SIMPLE_MAJORITY"))
                .andExpect(jsonPath("$.result.passRule.formula").value(Matchers.containsString("FOR > AGAINST")))
                .andExpect(jsonPath("$.result.forWeight").value(2))
                .andExpect(jsonPath("$.result.againstWeight").value(1))
                .andExpect(jsonPath("$.result.abstainWeight").value(1))
                .andExpect(jsonPath("$.result.baseWeight").value(3))
                .andExpect(jsonPath("$.result.outcome").value("PASSED"))
                .andExpect(jsonPath("$.verification.outcomeMatches").value(true))
                .andExpect(jsonPath("$.verification.verified").value(true));
        // Any signed-in member reads the result: Dev and Esha are tenants, Gita a committee member who owns nothing.
        for (Member reader : List.of(s.dev, s.esha, s.gita)) {
            mvc.perform(get("/api/v1/resolutions/{id}/tally", passes).with(reader.token)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.result.outcome").value("PASSED"))
                    .andExpect(jsonPath("$.result.passRule.type").value("SIMPLE_MAJORITY"));
        }

        UUID tie = id(motion(s, meeting, simple).andExpect(status().isCreated()));
        voteEveryLine(s, tie, 0, 1, 0, 1);
        close(s, tie, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.forWeight").value(2))
                .andExpect(jsonPath("$.result.againstWeight").value(2))
                .andExpect(jsonPath("$.result.outcome").value("FAILED"))
                .andExpect(jsonPath("$.verification.verified").value(true));

        UUID mostlyAbstained = id(motion(s, meeting, simple).andExpect(status().isCreated()));
        voteEveryLine(s, mostlyAbstained, 0, 2, 2, 2);
        close(s, mostlyAbstained, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.abstainWeight").value(3))
                .andExpect(jsonPath("$.result.baseWeight").value(1))
                .andExpect(jsonPath("$.result.outcome").value("PASSED"));
    }

    @Test
    void aSpecialMajorityPassesAtExactlyItsFractionAndFailsJustUnder() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);

        // For 2, against 1, abstain 1 under each rule.
        UUID twoThirds = id(motion(s, meeting, "{\"type\":\"SPECIAL_MAJORITY\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.passRule.numerator").value(2))
                .andExpect(jsonPath("$.passRule.denominator").value(3))
                .andExpect(jsonPath("$.passRule.base").value("VOTES_CAST")));
        voteEveryLine(s, twoThirds, 0, 2, 0, 1);
        close(s, twoThirds, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.baseWeight").value(3))
                .andExpect(jsonPath("$.result.outcome").value("PASSED"))
                .andExpect(jsonPath("$.verification.verified").value(true));

        UUID threeQuarters = id(motion(s, meeting,
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":3,\"denominator\":4}").andExpect(status().isCreated()));
        voteEveryLine(s, threeQuarters, 0, 2, 0, 1);
        close(s, threeQuarters, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.outcome").value("FAILED"));

        UUID ofTheRoll = id(motion(s, meeting, "{\"type\":\"SPECIAL_MAJORITY\",\"base\":\"ROLL_WEIGHT\"}")
                .andExpect(status().isCreated()));
        voteEveryLine(s, ofTheRoll, 0, 2, 0, 1);
        close(s, ofTheRoll, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.passRule.base").value("ROLL_WEIGHT"))
                .andExpect(jsonPath("$.result.baseWeight").value(4))
                .andExpect(jsonPath("$.result.outcome").value("FAILED"))
                .andExpect(jsonPath("$.verification.verified").value(true));
        mvc.perform(get("/api/v1/resolutions/{id}/tally", twoThirds).with(s.dev.token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.outcome").value("PASSED"));

        // Another society sees neither the resolution nor its result.
        Member outsider = memberOf(otherSociety());
        mvc.perform(get("/api/v1/resolutions/{id}/tally", twoThirds).with(outsider.token)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/resolutions/{id}", twoThirds).with(outsider.token)).andExpect(status().isNotFound());
        assertThat(inTenant(otherSociety(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_resolution_tally WHERE resolution_id = ?", Integer.class, twoThirds)))
                .isZero();
    }

    @Test
    void thePassRuleIsFrozenWithTheResolutionAndTheDatabaseChecksTheOutcome() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        for (String refused : List.of(
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":1,\"denominator\":2}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":2}",
                "{\"type\":\"SIMPLE_MAJORITY\",\"base\":\"ROLL_WEIGHT\"}",
                "{\"base\":\"VOTES_CAST\"}")) {
            motion(s, meeting, refused).andExpect(status().isBadRequest());
        }
        // A rule is for a motion: for, against and optionally abstain.
        motion(s, meeting, "[\"Red\",\"Blue\",\"Green\",\"Grey\"]", "{\"type\":\"SIMPLE_MAJORITY\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-RESOLUTION"));

        UUID resolution = id(motion(s, meeting, "{\"type\":\"SPECIAL_MAJORITY\"}").andExpect(status().isCreated()));
        mvc.perform(get("/api/v1/resolutions/{id}", resolution).with(s.chitra.token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.passRule.type").value("SPECIAL_MAJORITY"))
                .andExpect(jsonPath("$.quorumRequired").value(3));
        JdbcTemplate owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        // Once put, the rule never changes, even for the owner.
        for (String change : List.of(
                "UPDATE governance_resolution SET pass_rule = 'SIMPLE_MAJORITY', pass_numerator = NULL, pass_denominator = NULL WHERE id = ?",
                "UPDATE governance_resolution SET pass_numerator = 3, pass_denominator = 4 WHERE id = ?",
                "UPDATE governance_resolution SET pass_base = 'ROLL_WEIGHT' WHERE id = ?",
                "UPDATE governance_resolution SET quorum_required = 0 WHERE id = ?",
                "UPDATE governance_resolution SET pass_rule = NULL, pass_base = NULL, pass_numerator = NULL, pass_denominator = NULL WHERE id = ?")) {
            assertThatThrownBy(() -> owner.update(change, resolution)).as(change).isInstanceOf(DataAccessException.class);
        }
        assertThat(owner.queryForObject("SELECT has_column_privilege('societix_app', 'governance_resolution', 'pass_rule', 'UPDATE')",
                Boolean.class)).isFalse();

        // A tally is refused unless its outcome is what the rule gives for its totals and the frozen roll's weight.
        cast(s.chitra, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isCreated());
        TransactionTemplate ownerTransactions = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(flyway.getConfiguration().getDataSource()));
        owner.update("UPDATE governance_resolution SET status = 'CLOSED', closed_at = now(), closed_by = ? WHERE id = ?",
                s.farah.identity, resolution);
        String insert = """
                INSERT INTO governance_resolution_tally (tenant_id, resolution_id, roll_weight, ballot_count, ballot_weight,
                    participation_count, participation_weight, option_weights, option_ballots, merkle_root, tally_digest,
                    audit_operation_id, tallied_by, outcome)
                VALUES (?, ?, ?, 1, 1, 1, 1, '[1,0,0]', '[1,0,0]', ?, ?, ?, ?, ?)
                """;
        // One ballot of weight 1 against a quorum of 3: the rule holds but quorum is not met, so only FAILED is right.
        for (Object[] wrong : List.<Object[]>of(new Object[] {4, "PASSED"}, new Object[] {4, null}, new Object[] {1, "FAILED"})) {
            assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> {
                owner.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, s.id.toString());
                owner.update(insert, s.id, resolution, wrong[0], new byte[32], new byte[32], UUID.randomUUID(),
                        s.farah.identity, wrong[1]);
            })).as("roll weight %s, outcome %s", wrong[0], wrong[1]).hasStackTraceContaining("the tally's");
        }
        ownerTransactions.executeWithoutResult(status -> {
            owner.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, s.id.toString());
            owner.update(insert, s.id, resolution, 4, new byte[32], new byte[32], UUID.randomUUID(), s.farah.identity,
                    "FAILED");
        });
    }

    @Test
    void creatingABindingResolutionWithoutAPassRuleIsRefused() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        // Every resolution is binding (polls are the non-binding kind), so the API refuses one without a rule.
        for (String missing : List.of("", ",\"passRule\":null")) {
            String body = """
                    {"title":"Repaint the building","body":"Resolved.","options":["For","Against","Abstain"],
                     "closesAt":"%s"%s}
                    """.formatted(Instant.now().plus(Duration.ofDays(1)), missing);
            mvc.perform(post("/api/v1/meetings/{id}/resolutions", meeting).with(s.farah.token)
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                    .andExpect(jsonPath("$.errors[*].field").value(Matchers.contains("passRule")));
        }
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_resolution WHERE meeting_id = ?", Integer.class, meeting))).isZero();

        // The database refuses one too, and one whose quorum is not its meeting's frozen quorum.
        JdbcTemplate owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        TransactionTemplate ownerTransactions = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(flyway.getConfiguration().getDataSource()));
        String insert = """
                INSERT INTO governance_resolution (id, tenant_id, meeting_id, title, body, options, opens_at, closes_at,
                    created_by, idempotency_key, pass_rule, pass_base, quorum_required)
                VALUES (?, ?, ?, 'Repaint', '', '["For","Against"]', now(), now() + interval '1 day', ?, ?, ?, 'VOTES_CAST', ?)
                """;
        for (Object[] wrong : List.<Object[]>of(new Object[] {null, 3, "pass_rule"},
                new Object[] {"SIMPLE_MAJORITY", 1, "frozen quorum"})) {
            assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> {
                owner.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, s.id.toString());
                owner.update(insert, UUID.randomUUID(), s.id, meeting, s.farah.identity, UUID.randomUUID().toString(),
                        wrong[0], wrong[1]);
            })).as("rule %s, quorum %s", wrong[0], wrong[1]).hasStackTraceContaining((String) wrong[2]);
        }
    }

    @Test
    void aPassRuleOutOfBoundsIsTheDocumentedValidationResponse() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        // Each is an integer the body can carry but the rule refuses: SOC-400-VALIDATION-RESOLUTION. The first is
        // the value whose doubling wraps in int arithmetic to a positive number above the denominator.
        for (String refused : List.of(
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":-1500000000,\"denominator\":3}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":-2147483648,\"denominator\":1}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":-1,\"denominator\":3}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":0,\"denominator\":1}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":null,\"denominator\":3}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":2,\"denominator\":null}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":1,\"denominator\":0}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":-1,\"denominator\":-1}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":101,\"denominator\":101}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":2147483647,\"denominator\":2147483647}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":2147483647,\"denominator\":3}",
                "{\"type\":\"SIMPLE_MAJORITY\",\"numerator\":-1}")) {
            motion(s, meeting, refused).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-RESOLUTION"));
        }
        // Each overflows an integer, so the body itself is malformed: SOC-400-VALIDATION.
        for (String overflow : List.of(
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":3000000000,\"denominator\":3}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":2,\"denominator\":-3000000000}",
                "{\"type\":\"SPECIAL_MAJORITY\",\"numerator\":2,\"denominator\":99999999999999999999}")) {
            motion(s, meeting, overflow).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        }
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_resolution WHERE meeting_id = ?", Integer.class, meeting))).isZero();
    }

    /**
     * Java's stored shape ({@code new PassRule(...)}, which defaults nothing) and V66's
     * {@code governance_resolution_pass_rule_shape} check accept exactly the same rules: each row is tried in
     * both, and the database is given it as the owner, so only its constraints decide.
     */
    @Test
    void javaAndThePassRuleCheckAcceptTheSameRules() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        int quorum = inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT quorum_required FROM governance_voter_roll WHERE meeting_id = ?", Integer.class, meeting));
        JdbcTemplate owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        TransactionTemplate ownerTransactions = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(flyway.getConfiguration().getDataSource()));
        String insert = """
                INSERT INTO governance_resolution (id, tenant_id, meeting_id, title, body, options, opens_at, closes_at,
                    created_by, idempotency_key, pass_rule, pass_base, pass_numerator, pass_denominator, quorum_required)
                VALUES (?, ?, ?, 'Repaint', '', '["For","Against"]', now(), now() + interval '1 day', ?, ?, ?, ?, ?, ?, ?)
                """;
        String simple = "SIMPLE_MAJORITY";
        String special = "SPECIAL_MAJORITY";
        String cast = "VOTES_CAST";
        String roll = "ROLL_WEIGHT";
        // type, base, numerator, denominator, accepted
        List<Object[]> rules = List.of(
                new Object[] {simple, cast, null, null, true},
                new Object[] {simple, roll, null, null, false},
                new Object[] {simple, null, null, null, false},
                new Object[] {simple, cast, 2, 3, false},
                new Object[] {simple, cast, 2, null, false},
                new Object[] {simple, cast, null, 3, false},
                new Object[] {special, cast, 2, 3, true},
                new Object[] {special, roll, 2, 3, true},
                new Object[] {special, cast, 1, 1, true},
                new Object[] {special, cast, 51, 100, true},
                new Object[] {special, roll, 100, 100, true},
                new Object[] {special, cast, null, 3, false},
                new Object[] {special, cast, 2, null, false},
                new Object[] {special, cast, null, null, false},
                new Object[] {special, null, 2, 3, false},
                new Object[] {special, cast, 1, 2, false},
                new Object[] {special, cast, 50, 100, false},
                new Object[] {special, cast, 4, 3, false},
                new Object[] {special, cast, 101, 101, false},
                new Object[] {special, cast, 0, 1, false},
                new Object[] {special, cast, -1, 1, false},
                new Object[] {special, cast, -1_500_000_000, 3, false},
                new Object[] {special, cast, Integer.MIN_VALUE, 3, false},
                new Object[] {special, cast, Integer.MAX_VALUE, Integer.MAX_VALUE, false},
                new Object[] {special, cast, 1, 0, false},
                new Object[] {special, cast, -1, -1, false},
                new Object[] {null, cast, null, null, false},
                new Object[] {null, cast, 2, 3, false});
        for (Object[] rule : rules) {
            boolean javaAccepts;
            try {
                new com.societix.governance.domain.PassRule(
                        rule[0] == null ? null : com.societix.governance.domain.PassRule.Type.valueOf((String) rule[0]),
                        rule[1] == null ? null : com.societix.governance.domain.PassRule.Base.valueOf((String) rule[1]),
                        (Integer) rule[2], (Integer) rule[3]);
                javaAccepts = true;
            } catch (com.societix.governance.domain.VoteException refused) {
                javaAccepts = false;
            }
            boolean sqlAccepts;
            try {
                ownerTransactions.executeWithoutResult(status -> {
                    owner.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, s.id.toString());
                    owner.update(insert, UUID.randomUUID(), s.id, meeting, s.farah.identity, UUID.randomUUID().toString(),
                            rule[0], rule[1], rule[2], rule[3], quorum);
                    status.setRollbackOnly();
                });
                sqlAccepts = true;
            } catch (DataAccessException refused) {
                assertThat(refused).as("refused by a constraint, not by the guard")
                        .hasStackTraceContaining("violates");
                sqlAccepts = false;
            }
            String described = java.util.Arrays.toString(rule);
            assertThat(javaAccepts).as("Java, " + described).isEqualTo(rule[4]);
            assertThat(sqlAccepts).as("PostgreSQL, " + described).isEqualTo(rule[4]);
        }
    }

    @Test
    void quorumNotMetFailsEvenWithAClearMajority() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        Instant closesAt = Instant.now().plus(Duration.ofSeconds(4));
        // The roll weighs 4, so the Maharashtra default quorum is 3; it is frozen with the resolution.
        UUID resolution = id(briefMotion(s, meeting, closesAt).andExpect(status().isCreated())
                .andExpect(jsonPath("$.quorumRequired").value(3)));
        // Two for, none against: unanimous among those voting, but a turnout of 2.
        cast(s.asha, resolution, unitId(s.id, "A-101"), 0, receipt(resolution, 0)).andExpect(status().isCreated());
        cast(s.chitra, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isCreated());
        awaitClose(closesAt);
        close(s, resolution, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.forWeight").value(2))
                .andExpect(jsonPath("$.result.againstWeight").value(0))
                .andExpect(jsonPath("$.result.ruleMet").value(true))
                .andExpect(jsonPath("$.result.turnoutWeight").value(2))
                .andExpect(jsonPath("$.result.quorumRequired").value(3))
                .andExpect(jsonPath("$.result.quorumMet").value(false))
                .andExpect(jsonPath("$.result.outcome").value("FAILED"))
                .andExpect(jsonPath("$.verification.outcomeMatches").value(true))
                .andExpect(jsonPath("$.verification.verified").value(true));
    }

    @Test
    void exactlyAtQuorumPasses() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        Instant closesAt = Instant.now().plus(Duration.ofSeconds(4));
        UUID resolution = id(briefMotion(s, meeting, closesAt).andExpect(status().isCreated()));
        // Two for, one against: a turnout of 3, exactly the quorum.
        cast(s.asha, resolution, unitId(s.id, "A-101"), 0, receipt(resolution, 0)).andExpect(status().isCreated());
        cast(s.chitra, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isCreated());
        cast(s.farah, resolution, null, 1, receipt(resolution, 1)).andExpect(status().isCreated());
        awaitClose(closesAt);
        close(s, resolution, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.turnoutWeight").value(3))
                .andExpect(jsonPath("$.result.quorumRequired").value(3))
                .andExpect(jsonPath("$.result.quorumMet").value(true))
                .andExpect(jsonPath("$.result.ruleMet").value(true))
                .andExpect(jsonPath("$.result.outcome").value("PASSED"))
                .andExpect(jsonPath("$.verification.verified").value(true));
    }

    @Test
    void abstentionsCountTowardTurnout() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        Instant closesAt = Instant.now().plus(Duration.ofSeconds(4));
        UUID resolution = id(briefMotion(s, meeting, closesAt).andExpect(status().isCreated()));
        // Two for and one abstention: the abstention is no vote cast for the rule, but it brings turnout to 3.
        cast(s.asha, resolution, unitId(s.id, "A-101"), 0, receipt(resolution, 0)).andExpect(status().isCreated());
        cast(s.chitra, resolution, null, 0, receipt(resolution, 0)).andExpect(status().isCreated());
        cast(s.farah, resolution, null, 2, receipt(resolution, 2)).andExpect(status().isCreated());
        awaitClose(closesAt);
        close(s, resolution, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.abstainWeight").value(1))
                .andExpect(jsonPath("$.result.baseWeight").value(2))
                .andExpect(jsonPath("$.result.turnoutWeight").value(3))
                .andExpect(jsonPath("$.result.quorumMet").value(true))
                .andExpect(jsonPath("$.result.outcome").value("PASSED"))
                .andExpect(jsonPath("$.verification.verified").value(true));
    }

    // --- SOC-163: capex resolutions and live fund balances ---------------------------------------------

    /** AC 1 and AC 2: a spending resolution shows the fund's balance from the ledger, read live on each view. */
    @Test
    void aSpendingResolutionShowsTheLiveFundBalanceFromTheLedger() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        postJournal(s.id, "1000", "3100", 100_000);

        UUID resolution = id(spendingMotion(s, meeting, "[{\"accountCode\":\"3100\",\"amountMinor\":60000}]")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.spending.totalAmountMinor").value(60000))
                .andExpect(jsonPath("$.spending.funds[0].accountCode").value("3100"))
                .andExpect(jsonPath("$.spending.funds[0].accountName").value("Sinking Fund"))
                .andExpect(jsonPath("$.spending.funds[0].amountMinor").value(60000))
                .andExpect(jsonPath("$.spending.funds[0].balanceMinor").doesNotExist()));
        mvc.perform(get("/api/v1/resolutions/{id}/funds", resolution).with(s.asha.token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalAmountMinor").value(60000))
                .andExpect(jsonPath("$.atOpening.funds[0].balanceMinor").value(100000))
                .andExpect(jsonPath("$.atOpening.covered").value(true))
                .andExpect(jsonPath("$.live.funds[0].balanceMinor").value(100000))
                .andExpect(jsonPath("$.live.covered").value(true))
                .andExpect(jsonPath("$.inAuditChain").value(true));

        // The fund is drawn down after the vote opened: the live balance shows it at once, the opening one does not.
        postJournal(s.id, "3100", "1000", 50_000);
        String body = mvc.perform(get("/api/v1/resolutions/{id}/funds", resolution).with(s.chitra.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.atOpening.funds[0].balanceMinor").value(100000))
                .andExpect(jsonPath("$.atOpening.covered").value(true))
                .andExpect(jsonPath("$.live.funds[0].balanceMinor").value(50000))
                .andExpect(jsonPath("$.live.funds[0].covered").value(false))
                .andExpect(jsonPath("$.live.funds[0].shortfallMinor").value(10000))
                .andExpect(jsonPath("$.live.covered").value(false))
                .andReturn().getResponse().getContentAsString();
        JsonNode funds = jsonMapper.readTree(body);
        assertThat(Instant.parse(funds.get("live").get("asOf").asText()))
                .isAfter(Instant.parse(funds.get("atOpening").get("asOf").asText()));
        postJournal(s.id, "1000", "3100", 25_000);
        mvc.perform(get("/api/v1/resolutions/{id}/funds", resolution).with(s.asha.token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.live.funds[0].balanceMinor").value(75000));

        // The committee sees the balances; a member who is not on the roll sees what is proposed, not the balances.
        mvc.perform(get("/api/v1/resolutions/{id}/funds", resolution).with(s.gita.token)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/resolutions/{id}/funds", resolution).with(s.dev.token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SOC-403-FORBIDDEN-RESOLUTION"));
        mvc.perform(get("/api/v1/resolutions/{id}", resolution).with(s.dev.token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.spending.totalAmountMinor").value(60000));

        // A resolution that spends nothing has no funds.
        UUID plain = id(motion(s, meeting, "{\"type\":\"SIMPLE_MAJORITY\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.spending").value(Matchers.nullValue())));
        mvc.perform(get("/api/v1/resolutions/{id}/funds", plain).with(s.asha.token)).andExpect(status().isNotFound());

        // Another society sees neither the resolution, its funds nor its lines.
        Member outsider = memberOf(otherSociety());
        mvc.perform(get("/api/v1/resolutions/{id}/funds", resolution).with(outsider.token)).andExpect(status().isNotFound());
        assertThat(inTenant(otherSociety(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_resolution_spend WHERE resolution_id = ?", Integer.class, resolution)))
                .isZero();
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_resolution_spend WHERE resolution_id = ?", Integer.class, resolution)))
                .isOne();
    }

    /** A resolution that would spend more than a fund holds when it is put is refused, and nothing is put. */
    @Test
    void aResolutionSpendingMoreThanTheFundHoldsIsRefused() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        postJournal(s.id, "1000", "3200", 10_000);
        postJournal(s.id, "1000", "3100", 5_000);

        spendingMotion(s, meeting, "[{\"accountCode\":\"3200\",\"amountMinor\":10001}]")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-RESOLUTION"))
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("3200")));
        // Each fund must cover its own amount; the other fund's balance does not make up the difference.
        spendingMotion(s, meeting,
                "[{\"accountCode\":\"3200\",\"amountMinor\":10000},{\"accountCode\":\"3100\",\"amountMinor\":5001}]")
                .andExpect(status().isConflict());
        // A fund with no postings holds nothing.
        spendingMotion(s, meeting, "[{\"accountCode\":\"3300\",\"amountMinor\":1}]").andExpect(status().isConflict());
        for (String notAFund : List.of(
                "[{\"accountCode\":\"1000\",\"amountMinor\":1}]",
                "[{\"accountCode\":\"9999\",\"amountMinor\":1}]",
                "[{\"accountCode\":\"3200\",\"amountMinor\":1},{\"accountCode\":\"3200\",\"amountMinor\":1}]",
                "[{\"accountCode\":\"3200\",\"amountMinor\":9223372036854775807},{\"accountCode\":\"3100\",\"amountMinor\":1}]")) {
            spendingMotion(s, meeting, notAFund).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-RESOLUTION"));
        }
        for (String malformed : List.of("[]", "[{\"accountCode\":\"3200\",\"amountMinor\":0}]",
                "[{\"accountCode\":\"3200\",\"amountMinor\":-5}]", "[{\"accountCode\":\"3200\"}]",
                "[{\"amountMinor\":5}]")) {
            spendingMotion(s, meeting, malformed).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        }
        assertThat(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_resolution WHERE meeting_id = ?", Integer.class, meeting))).isZero();

        // Exactly the balance is covered; a replay returns the same resolution, other spending under the key does not.
        String key = UUID.randomUUID().toString();
        UUID exact = id(spendingMotion(s, meeting, "[{\"accountCode\":\"3200\",\"amountMinor\":10000}]", key)
                .andExpect(status().isCreated()));
        assertThat(id(spendingMotion(s, meeting, "[{\"accountCode\":\"3200\",\"amountMinor\":10000}]", key)
                .andExpect(status().isCreated()))).isEqualTo(exact);
        spendingMotion(s, meeting, "[{\"accountCode\":\"3200\",\"amountMinor\":9000}]", key)
                .andExpect(status().isConflict());
    }

    /** AC 3: the result of a spending resolution is recorded and audited, with its opening balances pinned. */
    @Test
    void theSpendingResultIsRecordedAndAudited() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        postJournal(s.id, "1000", "3100", 80_000);
        postJournal(s.id, "1000", "3200", 30_000);
        UUID resolution = id(spendingMotion(s, meeting,
                "[{\"accountCode\":\"3100\",\"amountMinor\":50000},{\"accountCode\":\"3200\",\"amountMinor\":20000}]")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.spending.totalAmountMinor").value(70000)));
        String funds = mvc.perform(get("/api/v1/resolutions/{id}/funds", resolution).with(s.farah.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.atOpening.funds[*].accountCode").value(Matchers.contains("3100", "3200")))
                .andExpect(jsonPath("$.atOpening.funds[*].balanceMinor").value(Matchers.contains(80000, 30000)))
                .andReturn().getResponse().getContentAsString();
        UUID frozen = UUID.fromString(jsonMapper.readTree(funds).get("auditOperationId").asText());

        voteEveryLine(s, resolution, 0, 0, 1, 0);
        close(s, resolution, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.outcome").value("PASSED"))
                .andExpect(jsonPath("$.verification.verified").value(true));

        List<String> actions = inTenant(s.id, () -> jdbc.queryForList("""
                SELECT action FROM audit_log WHERE tenant_id = ? AND resource_id = ? ORDER BY chain_position
                """, String.class, s.id, resolution));
        assertThat(actions).containsSubsequence("RESOLUTION_OPENED", "RESOLUTION_SPENDING_FROZEN", "RESOLUTION_TALLIED");
        assertThat(inTenant(s.id, () -> jdbc.queryForObject("""
                SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'RESOLUTION_SPENDING_FROZEN'
                  AND operation_id = ?
                """, Integer.class, s.id, frozen))).isOne();
        assertThat(inTenant(s.id, () -> auditLog.verify(s.id, auditLog.checkpoint(s.id).orElseThrow()).valid())).isTrue();

        JsonNode proposed = jsonMapper.readTree(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT payload::text FROM outbox WHERE event_type = 'governance.resolution.spending-proposed'"
                        + " AND payload->>'resolutionId' = ?", String.class, resolution.toString())));
        assertThat(proposed.get("totalMinor").asLong()).isEqualTo(70000);
        assertThat(proposed.get("funds").get(0).get("balanceAtOpeningMinor").asLong()).isEqualTo(80000);
        JsonNode decided = jsonMapper.readTree(inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT payload::text FROM outbox WHERE event_type = 'governance.resolution.spending-decided'"
                        + " AND payload->>'resolutionId' = ?", String.class, resolution.toString())));
        assertThat(decided.get("outcome").asText()).isEqualTo("PASSED");
        assertThat(decided.get("funds")).hasSize(2);
        assertThat(decided.toString()).doesNotContain("membership").doesNotContain("option");
        // After the close the opening balances stay as they were, and the live ones are still read on view.
        postJournal(s.id, "3100", "1000", 50_000);
        mvc.perform(get("/api/v1/resolutions/{id}/funds", resolution).with(s.asha.token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.atOpening.funds[0].balanceMinor").value(80000))
                .andExpect(jsonPath("$.live.funds[0].balanceMinor").value(30000))
                .andExpect(jsonPath("$.inAuditChain").value(true));
    }

    /** The database freezes a resolution's spending, reads its opening balances itself and refuses an overdraw. */
    @Test
    void theDatabaseFreezesTheSpendingAndChecksItAgainstTheLedger() throws Exception {
        Society s = society();
        UUID meeting = noticedMeeting(s);
        postJournal(s.id, "1000", "3100", 40_000);
        UUID resolution = id(spendingMotion(s, meeting, "[{\"accountCode\":\"3100\",\"amountMinor\":40000}]")
                .andExpect(status().isCreated()));
        UUID plain = id(motion(s, meeting, "{\"type\":\"SIMPLE_MAJORITY\"}").andExpect(status().isCreated()));
        long sinking = inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT id FROM ledger_account WHERE tenant_id = ? AND code = '3100'", Long.class, s.id));
        long reserve = inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT id FROM ledger_account WHERE tenant_id = ? AND code = '3300'", Long.class, s.id));
        long bank = inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT id FROM ledger_account WHERE tenant_id = ? AND code = '1000'", Long.class, s.id));
        JdbcTemplate owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        TransactionTemplate ownerTransactions = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(flyway.getConfiguration().getDataSource()));
        java.util.function.Consumer<String> refused = sql -> assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(
                status -> {
                    owner.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, s.id.toString());
                    owner.update(sql);
                })).as(sql).isInstanceOf(DataAccessException.class);
        String line = "INSERT INTO governance_resolution_spend (tenant_id, resolution_id, ledger_account_id, amount_minor,"
                + " account_code, account_name, balance_at_opening_minor, balance_as_of) VALUES ('" + s.id + "', '%s', %d, %d,"
                + " 'X', 'X', 999999999, now())";
        // No line after the transaction that put the resolution, none for one that declares no spend, none from a
        // non-fund account, and the claimed balance is replaced by the ledger's.
        refused.accept(line.formatted(resolution, reserve, 1));
        refused.accept(line.formatted(plain, sinking, 1));
        refused.accept("UPDATE governance_resolution_spend SET amount_minor = 1 WHERE resolution_id = '" + resolution + "'");
        refused.accept("DELETE FROM governance_resolution_spend WHERE resolution_id = '" + resolution + "'");
        refused.accept("UPDATE governance_resolution SET spend_minor = 1 WHERE id = '" + resolution + "'");
        assertThat(owner.queryForObject(
                "SELECT has_table_privilege('societix_app', 'governance_resolution_spend', 'UPDATE')", Boolean.class)).isFalse();

        // A resolution put with a declared spend: a line over the fund's ledger balance is refused even with a larger
        // claimed balance, a non-fund line is refused, and a resolution whose lines do not add up fails at commit.
        String putResolution = """
                INSERT INTO governance_resolution (id, tenant_id, meeting_id, title, body, options, opens_at, closes_at,
                    created_by, idempotency_key, pass_rule, pass_base, quorum_required, spend_minor)
                VALUES ('%s', '%s', '%s', 'Repaint', '', '["For","Against"]', now(), now() + interval '1 day', '%s', '%s',
                    'SIMPLE_MAJORITY', 'VOTES_CAST', (SELECT quorum_required FROM governance_voter_roll WHERE meeting_id = '%s'),
                    %d)
                """;
        // declared spend, then the lines: over the ledger balance, from a bank account, short of the total, none
        for (Object[] attempt : List.<Object[]>of(
                new Object[] {40_001L, List.of(line.formatted("%1$s", sinking, 40_001)), "exceeds the fund"},
                new Object[] {1L, List.of(line.formatted("%1$s", bank, 1)), "active fund account"},
                new Object[] {500L, List.of(line.formatted("%1$s", sinking, 100)), "add up to"},
                new Object[] {500L, List.<String>of(), "add up to"})) {
            UUID id = UUID.randomUUID();
            @SuppressWarnings("unchecked")
            List<String> lines = (List<String>) attempt[1];
            assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> {
                owner.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, s.id.toString());
                owner.update(putResolution.formatted(id, s.id, meeting, s.farah.identity, id, meeting, attempt[0]));
                lines.forEach(sql -> owner.update(sql.formatted(id)));
            })).as(lines.toString()).hasStackTraceContaining((String) attempt[2]);
        }
        UUID accepted = UUID.randomUUID();
        ownerTransactions.executeWithoutResult(status -> {
            owner.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, s.id.toString());
            owner.update(putResolution.formatted(accepted, s.id, meeting, s.farah.identity, accepted, meeting, 300));
            owner.update(line.formatted(accepted, sinking, 300));
        });
        assertThat(inTenant(s.id, () -> jdbc.queryForMap("""
                SELECT account_code, account_name, balance_at_opening_minor FROM governance_resolution_spend
                WHERE resolution_id = ?
                """, accepted))).containsEntry("account_code", "3100").containsEntry("account_name", "Sinking Fund")
                .containsEntry("balance_at_opening_minor", 40_000L);
        // The treasury's function and the stored balances use one definition.
        assertThat(inTenant(s.id, () -> jdbc.queryForObject("SELECT ledger_fund_balance(?, ?)", Long.class, s.id, sinking)))
                .isEqualTo(40_000L);
        assertThat(inTenant(otherSociety(), () -> jdbc.queryForObject(
                "SELECT ledger_fund_balance(?, ?)", Long.class, s.id, sinking))).as("another society reads nothing").isZero();
    }

    // --- fixtures -----------------------------------------------------------------------------------

    /** A simple-majority motion that proposes spending, the funds given as a JSON array. */
    private ResultActions spendingMotion(Society s, UUID meeting, String funds) throws Exception {
        return spendingMotion(s, meeting, funds, UUID.randomUUID().toString());
    }

    private ResultActions spendingMotion(Society s, UUID meeting, String funds, String key) throws Exception {
        String body = """
                {"title":"Replace the lifts","body":"Resolved that the lifts be replaced from the funds named.",
                 "options":["For","Against","Abstain"],"closesAt":"%s","passRule":{"type":"SIMPLE_MAJORITY"},
                 "spending":{"funds":%s}}
                """.formatted(Instant.now().plus(Duration.ofDays(1)).truncatedTo(java.time.temporal.ChronoUnit.DAYS),
                funds);
        return mvc.perform(post("/api/v1/meetings/{id}/resolutions", meeting).with(s.farah.token)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** Posts a balanced journal today, debiting one account and crediting another by code. */
    private void postJournal(UUID society, String debitCode, String creditCode, long amountMinor) {
        inTenant(society, () -> {
            long period = jdbc.queryForObject("""
                    SELECT id FROM accounting_period
                    WHERE tenant_id = ? AND status = 'OPEN' AND current_date BETWEEN starts_on AND ends_on
                    """, Long.class, society);
            UUID journal = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO ledger_transaction (id, tenant_id, txn_date, description, source_type, source_ref,
                        idempotency_key, period_id, posted_by)
                    VALUES (?, ?, current_date, 'SOC-163 test posting', 'TEST', ?, ?, ?, 'test')
                    """, journal, society, journal.toString(), journal.toString(), period);
            jdbc.update("""
                    INSERT INTO ledger_entry (tenant_id, txn_id, account_id, debit_minor, credit_minor)
                    SELECT tenant_id, ?, id, CASE WHEN code = ? THEN ? ELSE 0 END, CASE WHEN code = ? THEN ? ELSE 0 END
                    FROM ledger_account WHERE tenant_id = ? AND code IN (?, ?)
                    """, journal, debitCode, amountMinor, creditCode, amountMinor, society, debitCode, creditCode);
            return null;
        });
    }


    /** A simple-majority motion whose window ends soon, so it can be closed without every line voting. */
    private ResultActions briefMotion(Society s, UUID meeting, Instant closesAt) throws Exception {
        String body = """
                {"title":"Amend the bye-laws","body":"Resolved that the bye-laws be amended.",
                 "options":["For","Against","Abstain"],"closesAt":"%s","passRule":{"type":"SIMPLE_MAJORITY"}}
                """.formatted(closesAt);
        return mvc.perform(post("/api/v1/meetings/{id}/resolutions", meeting).with(s.farah.token)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static void awaitClose(Instant closesAt) throws InterruptedException {
        Thread.sleep(Math.max(0, Duration.between(Instant.now(), closesAt).toMillis() + 200));
    }

    private Society society() {
        UUID id = societies.onboard(new CreateSocietyRequest("E-voting " + UUID.randomUUID(), "1 Test Road, Pune", "MH")).getId();
        Member farah = member(id, "+919810000006", proposed("D-404", UnitRelationship.OWNER), Role.SECRETARY);
        Member asha = member(id, "+919810000001", proposed("A-101", UnitRelationship.OWNER), Role.OWNER);
        Member bhavesh = member(id, "+919810000002", existing(id, "A-101", UnitRelationship.OWNER), Role.OWNER);
        Member chitra = member(id, "+919810000003", proposed("B-202", UnitRelationship.OWNER), Role.OWNER);
        Member dev = member(id, "+919810000004", existing(id, "B-202", UnitRelationship.TENANT), Role.TENANT);
        Member esha = member(id, "+919810000005", proposed("C-303", UnitRelationship.TENANT), Role.TENANT);
        Member gita = member(id, "+919810000007", proposed("E-505", UnitRelationship.TENANT), Role.COMMITTEE_MEMBER);
        units.addOwner(id, unitId(id, "C-303"), new AddUnitOwnerRequest(asha.membership, 10000, null));
        mvc(() -> mvc.perform(put("/api/v1/governance/notice-policy").with(farah.token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"minimumNoticeDays\":14,\"confirmed\":true}"))
                .andExpect(status().isOk()));
        return new Society(id, asha, bhavesh, chitra, dev, esha, farah, gita);
    }

    private UUID otherSociety() {
        return societies.onboard(new CreateSocietyRequest("Other " + UUID.randomUUID(), "2 Test Road, Pune", "MH")).getId();
    }

    private Member memberOf(UUID society) {
        return member(society, "+919810000099", proposed("Z-1", UnitRelationship.OWNER), Role.SECRETARY);
    }

    private Member member(UUID society, String phone, UnitApplicationRequest unit, Role role) {
        String uid = "e-voting-" + UUID.randomUUID();
        MembershipResponse requested = memberships.requestMembership(uid, phone, society, MembershipType.RESIDENT, unit,
                "Voting Member", null);
        long version = memberships.approve(society, requested.membershipId(), Set.of(role), "platform-admin")
                .authorizationVersion();
        UUID identity = jdbc.queryForObject("SELECT id FROM identity_account WHERE firebase_uid = ?", UUID.class, uid);
        RequestPostProcessor token = jwt().jwt(jwt -> jwt.subject(uid)
                        .claim("userId", identity.toString()).claim("tenantId", society.toString())
                        .claim("authorizationVersion", version).claim("membershipAuthorizationVersion", version)
                        .claim("roles", List.of(role.name())))
                .authorities(new SimpleGrantedAuthority(role.authority()));
        return new Member(requested.membershipId(), identity, token);
    }

    private static UnitApplicationRequest proposed(String label, UnitRelationship relationship) {
        return new UnitApplicationRequest(null, new ProposedUnitDetails(label, "A", "1", BigDecimal.valueOf(800)), relationship);
    }

    private UnitApplicationRequest existing(UUID society, String label, UnitRelationship relationship) {
        return new UnitApplicationRequest(unitId(society, label), null, relationship);
    }

    private UUID unitId(UUID society, String label) {
        return inTenant(society, () -> jdbc.queryForObject("SELECT id FROM society_unit WHERE unit_label = ?", UUID.class, label));
    }

    private UUID meeting(Society s) throws Exception {
        String body = """
                {"type":"AGM","title":"Annual general meeting","agenda":"1. Repainting","venue":"Clubhouse","scheduledAt":"%s"}
                """.formatted(Instant.now().plus(Duration.ofDays(20)));
        return id(mvc.perform(post("/api/v1/meetings").with(s.farah.token)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()));
    }

    /** A meeting whose notice is issued, which freezes its voter roll. */
    private UUID noticedMeeting(Society s) throws Exception {
        UUID meeting = meeting(s);
        mvc.perform(post("/api/v1/meetings/{id}/notices", meeting).with(s.farah.token)).andExpect(status().isCreated());
        return meeting;
    }

    private ResultActions createResolution(Society s, UUID meeting, Instant opensAt, Instant closesAt) throws Exception {
        return createResolution(s.farah, meeting, opensAt, closesAt);
    }

    private ResultActions createResolution(Member by, UUID meeting, Instant opensAt, Instant closesAt) throws Exception {
        String body = """
                {"title":"Repaint the building","body":"Resolved that the building be repainted.",
                 "options":["For","Against","Abstain"],%s"closesAt":"%s","passRule":{"type":"SIMPLE_MAJORITY"}}
                """.formatted(opensAt == null ? "" : "\"opensAt\":\"" + opensAt + "\",", closesAt);
        return mvc.perform(post("/api/v1/meetings/{id}/resolutions", meeting).with(by.token)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** A motion (for, against, abstain) with the pass rule given as JSON. */
    private ResultActions motion(Society s, UUID meeting, String passRule) throws Exception {
        return motion(s, meeting, "[\"For\",\"Against\",\"Abstain\"]", passRule);
    }

    private ResultActions motion(Society s, UUID meeting, String options, String passRule) throws Exception {
        String body = """
                {"title":"Amend the bye-laws","body":"Resolved that the bye-laws be amended.","options":%s,
                 "closesAt":"%s","passRule":%s}
                """.formatted(options, Instant.now().plus(Duration.ofDays(1)), passRule);
        return mvc.perform(post("/api/v1/meetings/{id}/resolutions", meeting).with(s.farah.token)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** Every line of the roll votes: Asha for A-101 and C-303, Chitra for B-202, Farah for D-404. */
    private void voteEveryLine(Society s, UUID resolution, int a101, int c303, int b202, int d404) throws Exception {
        cast(s.asha, resolution, unitId(s.id, "A-101"), a101, receipt(resolution, a101)).andExpect(status().isCreated());
        cast(s.asha, resolution, unitId(s.id, "C-303"), c303, receipt(resolution, c303)).andExpect(status().isCreated());
        cast(s.chitra, resolution, null, b202, receipt(resolution, b202)).andExpect(status().isCreated());
        cast(s.farah, resolution, null, d404, receipt(resolution, d404)).andExpect(status().isCreated());
    }

    private UUID resolution(Society s, UUID meeting, Instant closesAt) throws Exception {
        return id(createResolution(s, meeting, null, closesAt).andExpect(status().isCreated())
                .andExpect(jsonPath("$.binding").value(true))
                .andExpect(jsonPath("$.acceptingBallots").value(true)));
    }

    /** What the voter's device does: draw a nonce and commit to the option. */
    private static Receipt receipt(UUID resolution, int option) {
        byte[] nonce = new byte[BallotCrypto.NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        return new Receipt(HEX.formatHex(nonce), HEX.formatHex(BallotCrypto.commitment(resolution, option, nonce)));
    }

    private static String ballotBody(UUID unitId, int option, Receipt receipt) {
        return """
                {%s"option":%d,"nonce":"%s","commitment":"%s"}
                """.formatted(unitId == null ? "" : "\"unitId\":\"" + unitId + "\",", option, receipt.nonce, receipt.commitment);
    }

    private ResultActions cast(Member voter, UUID resolution, UUID unitId, int option, Receipt receipt) throws Exception {
        return cast(voter, resolution, unitId, option, receipt, UUID.randomUUID().toString());
    }

    private ResultActions cast(Member voter, UUID resolution, UUID unitId, int option, Receipt receipt, String key)
            throws Exception {
        return mvc.perform(post("/api/v1/resolutions/{id}/ballots", resolution).with(voter.token)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(ballotBody(unitId, option, receipt)));
    }

    private ResultActions receiptOf(Member reader, UUID resolution, Receipt receipt) throws Exception {
        return mvc.perform(get("/api/v1/resolutions/{id}/receipts/{c}", resolution, receipt.commitment).with(reader.token));
    }

    private ResultActions close(Society s, UUID resolution, long version) throws Exception {
        return mvc.perform(post("/api/v1/resolutions/{id}/close", resolution).with(s.farah.token)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("If-Match", "\"" + version + "\""));
    }

    /** A transaction on another thread, kept open until {@code release} counts down, and its backend. */
    private record Held(int pid, CountDownLatch release, Future<?> done) {}

    private Held heldTransaction(ExecutorService pool, UUID society, Runnable work) throws InterruptedException {
        AtomicInteger pid = new AtomicInteger();
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> done = pool.submit(() -> transactions.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            pid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            begun.countDown();
            work.run();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("never released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }));
        assertThat(begun.await(10, TimeUnit.SECONDS)).isTrue();
        return new Held(pid.get(), release, done);
    }

    /** Waits until some backend is blocked on a lock that {@code pid} holds. */
    private void awaitBlockedBy(int pid) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))",
                Integer.class, pid) == 0) {
            assertThat(Instant.now()).as("a backend waits on %s", pid).isBefore(deadline);
            Thread.sleep(20);
        }
    }

    /** Waits until backend {@code pid} is itself blocked on a lock. */
    private void awaitWaiting(int pid) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (jdbc.queryForObject("SELECT cardinality(pg_blocking_pids(?))", Integer.class, pid) == 0) {
            assertThat(Instant.now()).as("backend %s waits", pid).isBefore(deadline);
            Thread.sleep(20);
        }
    }

    private List<String> rejectionReasons(Society s, UUID resolution) {
        return inTenant(s.id, () -> jdbc.queryForList(
                "SELECT reason FROM governance_ballot_rejection WHERE resolution_id = ? ORDER BY attempted_at",
                String.class, resolution));
    }

    private int rejectedAudits(Society s, UUID resolution) {
        return inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = 'VOTE_REJECTED' AND resource_id = ?", Integer.class,
                resolution));
    }

    private int participations(Society s, UUID resolution) {
        return inTenant(s.id, () -> jdbc.queryForObject(
                "SELECT count(*) FROM governance_ballot_participation WHERE resolution_id = ?", Integer.class, resolution));
    }

    /** The ballot box, counted as the owner role: the runtime role cannot read it. */
    private int ballotsAsOwner(UUID resolution) {
        return new JdbcTemplate(flyway.getConfiguration().getDataSource()).queryForObject(
                "SELECT count(*) FROM governance_ballot WHERE resolution_id = ?", Integer.class, resolution);
    }

    private UUID id(ResultActions created) throws Exception {
        return UUID.fromString(json(created).get("id").stringValue());
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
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
