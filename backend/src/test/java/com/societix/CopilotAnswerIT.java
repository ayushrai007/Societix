package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.copilot.data.MaskingDirectoryRepository;
import com.societix.copilot.domain.GenerationFailure;
import com.societix.copilot.domain.GenerationOutcome;
import com.societix.copilot.domain.GenerationRequest;
import com.societix.copilot.domain.GenerationResult;
import com.societix.copilot.domain.HashingKnowledgeEmbedder;
import com.societix.copilot.domain.KnowledgeEmbedder;
import com.societix.copilot.domain.KnowledgeSourceKind;
import com.societix.copilot.domain.ModelContextKind;
import com.societix.copilot.domain.PersonalDataMasker;
import com.societix.copilot.domain.TextGenerator;
import com.societix.copilot.internal.KnowledgeIndexService;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-181 part 2: grounded answers with citations. The model is a scripted fake {@link TextGenerator};
 * no test calls a live model or AWS.
 *
 * <ul>
 *   <li>a question returns an answer grounded in the society's sources, with citations —
 *       {@link #aHowToQuestionGetsAGroundedAnswerWithCitationsAndOneAccessLogRow()}</li>
 *   <li>it never surfaces another society's data — {@link #anotherSocietysSourcesReachNeitherTheCallerNorTheModel()}</li>
 *   <li>only HELP context reaches the model unless the guard is widened —
 *       {@link #ledgerContextIsKeptFromTheModelWhileTheGuardAllowsOnlyHelp()}</li>
 *   <li>who may ask — {@link #onlyMembersWhoMaySearchTheKnowledgeIndexMayAsk()}</li>
 *   <li>within the deadline, with a fallback — {@link #aModelThatNeverAnswersFallsBackWithinTheDeadline()},
 *       {@link #aFailedOrUnusableModelAnswerFallsBackToThePassages()}; a held-up stage before the model is
 *       cut off at the deadline too, with no model call —
 *       {@link #retrievalHeldUpInTheDatabaseIsCancelledAtTheDeadlineAndFallsBackWithoutTheModel()},
 *       {@link #aStuckEmbeddingIsCutOffAtTheDeadlineAndFallsBackWithoutTheModel()},
 *       {@link #aSafeQueryHeldUpInTheDatabaseIsCancelledAtTheDeadlineAndFallsBackWithThePassages()}</li>
 *   <li>figures come only from the safe query — {@link #figuresComeOnlyFromTheSafeQueryNeverFromModelText()}</li>
 *   <li>no prompt text in logs or metrics — {@link #noQuestionOrModelTextReachesLogsMetricsOrTheAccessLog(CapturedOutput)}</li>
 *   <li>a role downgrade narrows the next answer — {@link #aRoleDowngradeNarrowsTheNextAnswer()}</li>
 *   <li>the question reaches the model masked for personal data, with only the caller's own society's
 *       directory — {@link #personalDataInTheQuestionReachesTheModelOnlyAsPlaceholders()}; a question that
 *       cannot be masked is never sent — {@link #aQuestionThatCannotBeMaskedIsNeverSentToTheModel()};
 *       workers' and recent visitors' names are masked too, and the member sees their own words back —
 *       {@link #workersAndRecentVisitorsNamesAreMaskedAndTheMemberSeesTheirOwnWordsBack()}; a number typed
 *       in a local script never reaches the model in any script —
 *       {@link #aNumberTypedInALocalScriptNeverReachesTheModelInAnyScriptAndComesBackAsTyped()}</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "societix.outbox.poller.enabled=false",
        "societix.copilot.qa.requests-per-user-per-minute=8"})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, CopilotAnswerIT.FakeModelConfiguration.class})
class CopilotAnswerIT {

    private static final String APPROVE_MEMBER = "6b0c3f1e-5a8d-4e27-9a51-180000000001";
    private static final String HOW_TO = "How do I approve a new member?";
    private static final String TOTALS =
            "What are the debit and credit totals for each ledger account from 2026-01-01 to 2026-02-28?";
    private static final String SINKING_FUND = "What did the sinking fund resolution say about renovation?";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate owner;
    private final KnowledgeIndexService knowledge;
    private final JsonMapper jsonMapper;
    private final FakeModel model;
    private final MeterRegistry meters;
    private final DataSource ownerDataSource;
    private final StickyEmbedder embedder;
    private final FailableDirectory directory;

    @Autowired
    CopilotAnswerIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                    JsonMapper jsonMapper, PlatformTransactionManager transactionManager, Flyway flyway,
                    KnowledgeIndexService knowledge, FakeModel model, MeterRegistry meters,
                    StickyEmbedder embedder, FailableDirectory directory) {
        this.mockMvc = mockMvc;
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.ownerDataSource = flyway.getConfiguration().getDataSource();
        this.owner = new JdbcTemplate(ownerDataSource);
        this.embedder = embedder;
        this.directory = directory;
        this.knowledge = knowledge;
        this.jsonMapper = jsonMapper;
        this.model = model;
        this.meters = meters;
    }

    @BeforeEach
    void resetModel() {
        model.reset();
        embedder.release();
        directory.failing(false);
    }

    @Test
    void personalDataInTheQuestionReachesTheModelOnlyAsPlaceholders() throws Exception {
        UUID society = fixtures.society();
        Member secretary = fixtures.member(society, "SECRETARY");
        Member rohit = fixtures.member(society, "OWNER");
        named(rohit, "Rohit Sharma");
        UUID flat = unit(society, "Tower B", "1204");
        fixtures.inTenant(society, () -> jdbcTemplate.update("""
                INSERT INTO vehicle (tenant_id, id, unit_id, registration_no_normalised, registration_display, kind,
                                     registered_by)
                VALUES (?, ?, ?, 'UP32ZZ01', 'UP 32 ZZ 01', 'TWO_WHEELER', ?)
                """, society, UUID.randomUUID(), flat, secretary.membershipId()));
        // Another society's member: their name is in no directory this question is masked with.
        named(fixtures.member(fixtures.society(), "OWNER"), "Lakshmi Iyer");
        model.answers("Open Members and approve [PERSON_1] of [UNIT_1] if the details match [1].");

        String question = "How do I approve a new member? Rohit Sharma of Tower B 1204, 98765 43210, "
                + "scooter UP 32 ZZ 01, and Iyer";
        // The member sees their own words where the model kept a placeholder from their question.
        ask(secretary, question)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ANSWERED"))
                .andExpect(jsonPath("$.answer").value(
                        "Open Members and approve Rohit Sharma of Tower B 1204 if the details match [1]."))
                .andExpect(jsonPath("$.citations[0].sourceKind").value("HELP"));

        GenerationRequest sent = model.only();
        assertThat(sent.userText()).isEqualTo(
                "How do I approve a new member? [PERSON_1] of [UNIT_1], [PHONE_1], scooter [VEHICLE_1], and Iyer");
        assertThat(sent.systemPrompt()).contains("[PERSON_1]").doesNotContain("Rohit");
        assertThat(sent.contextChunks()).allSatisfy(chunk -> assertThat(chunk.text())
                .doesNotContain("Rohit").doesNotContain("Sharma").doesNotContain("98765"));
        assertThat(sent.toString()).doesNotContain("Rohit").doesNotContain("Sharma").doesNotContain("1204")
                .doesNotContain("98765").doesNotContain("UP 32");
    }

    @Test
    void workersAndRecentVisitorsNamesAreMaskedAndTheMemberSeesTheirOwnWordsBack() throws Exception {
        UUID society = fixtures.society();
        Member secretary = fixtures.member(society, "SECRETARY");
        worker(secretary, "Ramesh Yadav");
        UUID flat = unit(society, "Tower C", "702");
        visitor(society, flat, "Kavita Menon", Duration.ZERO);
        // A check-in older than the longest retention is not a recent visitor.
        visitor(society, flat, "Farhan Akhtar", Duration.ofDays(40));
        // Another society's worker: their name is in no directory this question is masked with.
        UUID other = fixtures.society();
        worker(fixtures.member(other, "SECRETARY"), "Bhavesh Thakkar");
        // [PERSON_3] was not in the question: the model made it up, and it is shown as written.
        model.answers("Open Members; [PERSON_1] and [PERSON_2] are not members, and neither is [PERSON_3] [1].");

        String question = "How do I approve a new member? Yadav, Kavita, Thakkar, Akhtar";
        ask(secretary, question)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.status").value("ANSWERED"))
                .andExpect(jsonPath("$.answer").value(
                        "Open Members; Yadav and Kavita are not members, and neither is [PERSON_3] [1]."));

        // The exact prompt: the worker and the recent visitor masked, the other society's worker and the
        // old visitor as typed.
        GenerationRequest sent = model.only();
        assertThat(sent.userText()).isEqualTo(
                "How do I approve a new member? [PERSON_1], [PERSON_2], Thakkar, Akhtar");
        // Nothing the model receives carries the member's words for a placeholder.
        assertThat(sent.toString()).doesNotContain("Ramesh").doesNotContain("Yadav").doesNotContain("Kavita")
                .doesNotContain("Menon");
    }

    @Test
    void aNumberTypedInALocalScriptNeverReachesTheModelInAnyScriptAndComesBackAsTyped() throws Exception {
        UUID society = fixtures.society();
        Member member = fixtures.member(society, "OWNER");
        model.answers("Open Members; the committee will call [PHONE_1] about [UNIT_1] and check [AADHAAR_1] [1].");

        // A question with Marathi in it: a mobile number in Devanagari digits, the same number again mixing
        // Devanagari and ASCII, a flat and an Aadhaar number in Devanagari.
        String mobile = "९८७६५ ४३२१०";
        String mixed = "९८७६५43210";
        String flat = "B-१२०४";
        String aadhaar = "२३४५ ६७८९ ०१२४";
        String question = "How do I approve a new member request? मोबाइल " + mobile + " (" + mixed + "), unit number "
                + flat + ", आधार " + aadhaar;
        ask(member, question)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ANSWERED"))
                .andExpect(jsonPath("$.answer").value("Open Members; the committee will call " + mobile + " about "
                        + flat + " and check " + aadhaar + " [1]."));

        // The exact prompt: every one of the member's numbers is a placeholder.
        GenerationRequest sent = model.only();
        assertThat(sent.userText()).isEqualTo(
                "How do I approve a new member request? मोबाइल [PHONE_1] ([PHONE_1]), unit number [UNIT_1], आधार [AADHAAR_1]");
        // Nothing the model receives carries the member's digits, neither as typed nor as ASCII.
        for (String digits : List.of("९८७६५", "४३२१०", "१२०४", "२३४५", "६७८९", "०१२४",
                "98765", "43210", "1204", "2345", "6789", "0124")) {
            assertThat(sent.toString()).doesNotContain(digits);
        }
        assertThat(sent.toString().codePoints().filter(c -> c >= 0x0966 && c <= 0x096F)).isEmpty();
    }

    @Test
    void aQuestionThatCannotBeMaskedIsNeverSentToTheModel() throws Exception {
        UUID society = fixtures.society();
        Member member = fixtures.member(society, "OWNER");
        model.answers("never used [1].");

        // The directory cannot be read: the passages come back, and the model is not called.
        directory.failing(true);
        ask(member, HOW_TO)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.reason").value("MASKING_UNAVAILABLE"))
                .andExpect(jsonPath("$.answer").doesNotExist())
                .andExpect(jsonPath("$.citations[0].sourceRef").value("help/approve-a-member"));
        directory.failing(false);

        // The directory read held up in the database is cut off at the deadline like any other stage.
        long begun = System.nanoTime();
        JsonNode late = whileLocked("vehicle", () -> read(ask(member, HOW_TO)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.reason").value("DEADLINE"))
                .andExpect(jsonPath("$.citations[0].sourceRef").value("help/approve-a-member"))));
        assertWithinDeadline(late, Duration.ofNanos(System.nanoTime() - begun));
        assertThat(waitingFor("vehicle")).isZero();
        assertThat(model.requests).isEmpty();

        // With the directory back, the same question is answered.
        ask(member, HOW_TO).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ANSWERED"));
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void aHowToQuestionGetsAGroundedAnswerWithCitationsAndOneAccessLogRow() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.answers("Open Members, then Pending requests, and approve the request if the details match [1].");

        JsonNode answer = read(ask(member, HOW_TO)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ANSWERED"))
                .andExpect(jsonPath("$.answer").value(Matchers.startsWith("Open Members")))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.figures").doesNotExist())
                .andExpect(jsonPath("$.citations.length()").value(1))
                .andExpect(jsonPath("$.citations[0].index").value(1))
                .andExpect(jsonPath("$.citations[0].sourceKind").value("HELP"))
                .andExpect(jsonPath("$.citations[0].sourceId").value(APPROVE_MEMBER))
                .andExpect(jsonPath("$.citations[0].sourceRef").value("help/approve-a-member"))
                .andExpect(jsonPath("$.citations[0].title").value("How to approve a new member"))
                .andExpect(jsonPath("$.citations[0].version").value(1))
                .andExpect(jsonPath("$.citations[0].effectiveFrom").value("2026-12-25"))
                .andExpect(jsonPath("$.citations[0].chunkOrdinal").value(0))
                .andExpect(jsonPath("$.timing.deadlineMillis").value(2500)));
        JsonNode citation = answer.get("citations").get(0);
        assertThat(citation.get("excerptSha256").stringValue()).isEqualTo(sha256(citation.get("excerpt").stringValue()));
        assertThat(answer.get("timing").get("elapsedMillis").asLong()).isLessThan(2500);

        GenerationRequest sent = model.only();
        assertThat(sent.useCase()).isEqualTo("answers");
        assertThat(sent.userText()).isEqualTo(HOW_TO);
        assertThat(sent.deadline()).isLessThan(Duration.ofMillis(2500));
        assertThat(sent.contextChunks()).isNotEmpty().allSatisfy(chunk ->
                assertThat(chunk.kind()).isEqualTo(ModelContextKind.HELP));
        assertThat(sent.contextChunks().get(0).sourceId()).isEqualTo("[1]");

        UUID id = UUID.fromString(answer.get("id").stringValue());
        List<Map<String, Object>> log = owner.queryForList(
                "SELECT kind, subject_type, subject_id, purpose, actor_identity_id FROM access_log WHERE tenant_id = ?",
                member.tenant());
        assertThat(log).singleElement().satisfies(row -> {
            assertThat(row.get("kind")).isEqualTo("COPILOT_QUERY");
            assertThat(row.get("subject_type")).isEqualTo("copilot_answer");
            assertThat(row.get("subject_id")).isEqualTo(id);
            assertThat(row.get("purpose")).isEqualTo("Copilot answer");
            assertThat(row.get("actor_identity_id")).isEqualTo(member.userId());
        });
    }

    @Test
    void theModelMayAbstainAndAQuestionNothingMatchesAbstainsWithoutAModelCall() throws Exception {
        Member member = fixtures.member(fixtures.society(), "TENANT");
        model.answers("NO_ANSWER");
        ask(member, HOW_TO)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABSTAINED"))
                .andExpect(jsonPath("$.reason").value("NOT_IN_SOURCES"))
                .andExpect(jsonPath("$.handoff").value("ASK_THE_COMMITTEE"))
                .andExpect(jsonPath("$.answer").doesNotExist())
                .andExpect(jsonPath("$.citations[0].sourceRef").value("help/approve-a-member"));
        assertThat(model.requests).hasSize(1);

        ask(member, "zqxv wibble plonk")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABSTAINED"))
                .andExpect(jsonPath("$.reason").value("NO_SOURCES"))
                .andExpect(jsonPath("$.handoff").value("ASK_THE_COMMITTEE"))
                .andExpect(jsonPath("$.citations").isEmpty());
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void anotherSocietysSourcesReachNeitherTheCallerNorTheModel() throws Exception {
        UUID societyA = fixtures.society();
        UUID societyB = fixtures.society();
        UUID sourceA = sinkingFundSource(societyA);
        model.answers("Open Members, then Pending requests [1].");

        for (Member caller : List.of(fixtures.member(societyB, "TREASURER"), fixtures.member(societyB, "OWNER"),
                fixtures.member(societyA, "OWNER"))) {
            String body = ask(caller, SINKING_FUND)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ABSTAINED"))
                    .andExpect(jsonPath("$.reason").value("NO_SOURCES"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain(sourceA.toString()).doesNotContainIgnoringCase("lift renovation");
        }
        // A how-to question from society B: the model sees only HELP, never society A's text.
        ask(fixtures.member(societyB, "TREASURER"), "How do I approve a new member for the sinking fund renovation?")
                .andExpect(status().isOk());
        assertThat(model.requests).allSatisfy(request -> assertThat(request.contextChunks())
                .allSatisfy(chunk -> assertThat(chunk.text()).doesNotContainIgnoringCase("renovation")));
    }

    @Test
    void ledgerContextIsKeptFromTheModelWhileTheGuardAllowsOnlyHelp() throws Exception {
        UUID society = fixtures.society();
        UUID source = sinkingFundSource(society);
        model.answers("The fund pays for the lift [1].");

        ask(fixtures.member(society, "TREASURER"), SINKING_FUND)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.reason").value("NO_ALLOWED_CONTEXT"))
                .andExpect(jsonPath("$.answer").doesNotExist())
                .andExpect(jsonPath("$.citations[0].sourceKind").value("LEDGER"))
                .andExpect(jsonPath("$.citations[0].sourceId").value(source.toString()))
                .andExpect(jsonPath("$.citations[0].excerpt").value(Matchers.containsString("lift renovation")));
        assertThat(model.requests).as("no model call at all").isEmpty();
    }

    @Test
    void onlyMembersWhoMaySearchTheKnowledgeIndexMayAsk() throws Exception {
        UUID society = fixtures.society();
        for (String role : List.of("SECRETARY", "TREASURER", "COMMITTEE_MEMBER", "OWNER", "TENANT", "GUARD", "AUDITOR")) {
            model.answers("Approve the request [1].");
            ask(fixtures.member(society, role), HOW_TO).andExpect(status().isOk());
        }
        for (String role : List.of("FACILITY_MANAGER", "ACCOUNTANT")) {
            ask(fixtures.member(society, role), HOW_TO).andExpect(status().isForbidden());
        }
        mockMvc.perform(post("/api/v1/copilot/answers").contentType("application/json")
                        .content("{\"question\":\"" + HOW_TO + "\"}"))
                .andExpect(status().isUnauthorized());
        assertThat(model.requests).hasSize(7);

        Member owner = fixtures.member(society, "OWNER");
        for (String body : List.of("{\"question\":\"x\"}", "{}", "{\"question\":\"" + "a".repeat(501) + "\"}")) {
            mockMvc.perform(post("/api/v1/copilot/answers").with(fixtures.as(owner)).contentType("application/json")
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-COPILOT-ANSWER"));
        }
        mockMvc.perform(post("/api/v1/copilot/answers").with(fixtures.as(owner)).contentType("application/json")
                        .content("{\"question\":\"" + HOW_TO + "\",\"sql\":\"SELECT 1\"}"))
                .andExpect(status().isBadRequest());
        assertThat(model.requests).hasSize(7);
    }

    @Test
    void aPersonWhoAsksTooOftenIsSlowedDown() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.answers("Approve the request [1].");
        for (int question = 0; question < 8; question++) {
            ask(member, HOW_TO).andExpect(status().isOk());
        }
        ask(member, HOW_TO)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("SOC-429-RATE-LIMITED"));
        ask(fixtures.member(member.tenant(), "OWNER"), HOW_TO).andExpect(status().isOk());
        assertThat(model.requests).hasSize(9);
    }

    @Test
    void aModelThatNeverAnswersFallsBackWithinTheDeadline() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.hangs();

        long started = System.nanoTime();
        JsonNode answer = read(ask(member, HOW_TO)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.reason").value("MODEL_TIMEOUT"))
                .andExpect(jsonPath("$.answer").doesNotExist())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("unavailable")))
                .andExpect(jsonPath("$.citations[0].sourceRef").value("help/approve-a-member"))
                .andExpect(jsonPath("$.citations[0].excerpt").isNotEmpty()));
        Duration wall = Duration.ofNanos(System.nanoTime() - started);

        assertThat(answer.get("timing").get("elapsedMillis").asLong()).isLessThan(2500);
        assertThat(wall).isLessThan(Duration.ofMillis(3500));
        assertThat(model.only().deadline()).isLessThanOrEqualTo(Duration.ofMillis(2400));
    }

    @Test
    void retrievalHeldUpInTheDatabaseIsCancelledAtTheDeadlineAndFallsBackWithoutTheModel() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.answers("never used [1].");

        long started = System.nanoTime();
        JsonNode answer = whileLocked("knowledge_chunk", () -> {
            JsonNode body = read(ask(member, HOW_TO)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("FALLBACK"))
                    .andExpect(jsonPath("$.reason").value("DEADLINE"))
                    .andExpect(jsonPath("$.answer").doesNotExist())
                    .andExpect(jsonPath("$.message").value(Matchers.containsString("unavailable")))
                    .andExpect(jsonPath("$.citations").isEmpty()));
            // The server cancelled the search: nothing is left waiting for the lock once the answer is back.
            assertThat(waitingFor("knowledge_chunk")).isZero();
            return body;
        });
        Duration wall = Duration.ofNanos(System.nanoTime() - started);

        assertWithinDeadline(answer, wall);
        assertThat(model.requests).isEmpty();
        // The limit was local to the cancelled transaction: pooled connections keep the server default,
        // and the next question is answered as usual.
        for (int check = 0; check < 3; check++) {
            assertThat(jdbcTemplate.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("0");
        }
        model.answers("Open Members, then Pending requests [1].");
        ask(fixtures.member(member.tenant(), "OWNER"), HOW_TO)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ANSWERED"));
    }

    @Test
    void aStuckEmbeddingIsCutOffAtTheDeadlineAndFallsBackWithoutTheModel() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.answers("never used [1].");
        embedder.stick();
        try {
            long started = System.nanoTime();
            JsonNode answer = read(ask(member, HOW_TO)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("FALLBACK"))
                    .andExpect(jsonPath("$.reason").value("DEADLINE"))
                    .andExpect(jsonPath("$.citations").isEmpty()));
            Duration wall = Duration.ofNanos(System.nanoTime() - started);

            assertWithinDeadline(answer, wall);
            assertThat(model.requests).isEmpty();
        } finally {
            embedder.release();
        }
    }

    @Test
    void aSafeQueryHeldUpInTheDatabaseIsCancelledAtTheDeadlineAndFallsBackWithThePassages() throws Exception {
        UUID society = societyWithLedger();
        Member treasurer = fixtures.member(society, "TREASURER");
        model.answers("never used [1].");

        long started = System.nanoTime();
        JsonNode answer = whileLocked("ledger_entry", () -> {
            JsonNode body = read(ask(treasurer, TOTALS)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("FALLBACK"))
                    .andExpect(jsonPath("$.reason").value("DEADLINE"))
                    .andExpect(jsonPath("$.answer").doesNotExist())
                    .andExpect(jsonPath("$.figures").doesNotExist())
                    .andExpect(jsonPath("$.citations[0].sourceRef").value("help/read-the-trial-balance")));
            assertThat(waitingFor("ledger_entry")).isZero();
            return body;
        });
        Duration wall = Duration.ofNanos(System.nanoTime() - started);

        assertWithinDeadline(answer, wall);
        assertThat(model.requests).isEmpty();
        assertThat(answer.get("citations")).allSatisfy(citation ->
                assertThat(citation.get("sourceKind").stringValue()).isNotEqualTo("QUERY"));
        // Cut off, not answered: the access-log row stands, and no query is logged as answered.
        assertThat(owner.queryForObject("SELECT count(*) FROM copilot_query_log WHERE tenant_id = ?", Integer.class,
                society)).isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM access_log WHERE tenant_id = ? AND kind = 'COPILOT_QUERY'",
                Integer.class, society)).isEqualTo(1);
    }

    @Test
    void anAccessLogRowHeldUpInTheDatabaseFailsTheQuestionByTheDeadlineWithoutReadingOrAnswering()
            throws Exception {
        UUID society = societyWithLedger();
        Member treasurer = fixtures.member(society, "TREASURER");
        model.answers("never used [1].");

        // The table locked by another transaction, and the access-log sealer's own exclusive lock for the
        // society, which a row's shared lock waits for: either holds the insert until the deadline.
        Map<String, String> holders = Map.of(
                "access_log", "LOCK TABLE access_log IN ACCESS EXCLUSIVE MODE",
                "advisory", "SELECT pg_advisory_xact_lock(hashtextextended('societix.access-log:" + society + "', 0))");
        for (Map.Entry<String, String> holder : holders.entrySet()) {
            long started = System.nanoTime();
            whileHolding(holder.getValue(), () -> {
                ask(treasurer, TOTALS)
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                        .andExpect(header().string("Retry-After", "1"))
                        .andExpect(jsonPath("$.type").value("https://errors.societix.dev/service-unavailable"))
                        .andExpect(jsonPath("$.code").value("SOC-503-SERVICE-UNAVAILABLE-COPILOT-AUDIT"))
                        .andExpect(jsonPath("$.status").value(503))
                        .andExpect(jsonPath("$.traceId").isNotEmpty())
                        .andExpect(jsonPath("$.answer").doesNotExist())
                        .andExpect(jsonPath("$.citations").doesNotExist())
                        .andExpect(jsonPath("$.figures").doesNotExist());
                // The server cancelled the insert: nothing is left waiting once the response is back.
                assertThat(owner.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted"
                        + " AND (relation = 'access_log'::regclass OR locktype = 'advisory')", Integer.class))
                        .as(holder.getKey()).isZero();
                return null;
            });
            Duration wall = Duration.ofNanos(System.nanoTime() - started);

            // Held up until the deadline (minus the reserve), and answered by it, filters included.
            assertThat(wall).as(holder.getKey()).isBetween(Duration.ofMillis(2000), Duration.ofMillis(3000));
        }

        // No answer without its audit: nothing was retrieved, queried or sent to the model, and no row stands.
        assertThat(model.requests).isEmpty();
        assertThat(owner.queryForObject("SELECT count(*) FROM copilot_query_log WHERE tenant_id = ?", Integer.class,
                society)).isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM access_log WHERE tenant_id = ?", Integer.class,
                society)).isZero();
        assertThat(meters.find("societix.copilot.answer").tag("status", "unavailable")
                .tag("reason", "audit_deadline").timer()).isNotNull();
        // The limit was local to the cancelled transaction: pooled connections keep the server default,
        // and once nothing holds the table the same question is answered with its row and its figures.
        for (int check = 0; check < 3; check++) {
            assertThat(jdbcTemplate.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("0");
        }
        ask(treasurer, TOTALS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.figures.template").value("ACCOUNT_TOTALS"));
        assertThat(owner.queryForObject("SELECT count(*) FROM access_log WHERE tenant_id = ? AND kind = 'COPILOT_QUERY'",
                Integer.class, society)).isEqualTo(1);
    }

    @Test
    void aQueryLogRowHeldUpInTheDatabaseKeepsTheFiguresBackAndFallsBackWithThePassagesByTheDeadline()
            throws Exception {
        UUID society = societyWithLedger();
        Member treasurer = fixtures.member(society, "TREASURER");
        model.answers("never used [1].");

        long started = System.nanoTime();
        JsonNode answer = whileLocked("copilot_query_log", () -> {
            JsonNode body = read(ask(treasurer, TOTALS)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("FALLBACK"))
                    .andExpect(jsonPath("$.reason").value("DEADLINE"))
                    .andExpect(jsonPath("$.answer").doesNotExist())
                    .andExpect(jsonPath("$.figures").doesNotExist())
                    .andExpect(jsonPath("$.citations[0].sourceRef").value("help/read-the-trial-balance")));
            assertThat(waitingFor("copilot_query_log")).isZero();
            return body;
        });
        Duration wall = Duration.ofNanos(System.nanoTime() - started);

        assertWithinDeadline(answer, wall);
        assertThat(model.requests).isEmpty();
        // The query ran, but its row could not be written, so none of its rows is shown or cited.
        assertThat(answer.get("citations")).allSatisfy(citation ->
                assertThat(citation.get("sourceKind").stringValue()).isNotEqualTo("QUERY"));
        assertThat(owner.queryForObject("SELECT count(*) FROM copilot_query_log WHERE tenant_id = ?", Integer.class,
                society)).isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM access_log WHERE tenant_id = ? AND kind = 'COPILOT_QUERY'",
                Integer.class, society)).isEqualTo(1);
        for (int check = 0; check < 3; check++) {
            assertThat(jdbcTemplate.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("0");
        }
    }

    @Test
    void aFailedOrUnusableModelAnswerFallsBackToThePassages() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        Map<Function<GenerationRequest, GenerationOutcome>, String> cases = new java.util.LinkedHashMap<>();
        cases.put(request -> new GenerationFailure(GenerationFailure.Reason.UNAVAILABLE, "fake outage"), "MODEL_UNAVAILABLE");
        cases.put(request -> new GenerationFailure(GenerationFailure.Reason.DISABLED, "fake off"), "MODEL_DISABLED");
        cases.put(request -> new GenerationFailure(GenerationFailure.Reason.TIMEOUT, "fake slow"), "MODEL_TIMEOUT");
        cases.put(request -> result("Approve it as source [9] says."), "MODEL_BAD_RESPONSE");
        cases.put(request -> result("Approve it within 3 days [1]."), "UNGROUNDED_NUMBERS");
        for (Map.Entry<Function<GenerationRequest, GenerationOutcome>, String> each : cases.entrySet()) {
            model.behaviour = request -> CompletableFuture.completedFuture(each.getKey().apply(request));
            ask(fixtures.member(member.tenant(), "OWNER"), HOW_TO)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("FALLBACK"))
                    .andExpect(jsonPath("$.reason").value(each.getValue()))
                    .andExpect(jsonPath("$.answer").doesNotExist())
                    .andExpect(jsonPath("$.citations[0].sourceRef").value("help/approve-a-member"));
        }
    }

    @Test
    void figuresComeOnlyFromTheSafeQueryNeverFromModelText() throws Exception {
        UUID society = societyWithLedger();
        Member treasurer = fixtures.member(society, "TREASURER");

        model.answers("Your bank account shows debits of 99999 [1].");
        String body = ask(treasurer, TOTALS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.reason").value("UNGROUNDED_NUMBERS"))
                .andExpect(jsonPath("$.answer").doesNotExist())
                .andExpect(jsonPath("$.figures.template").value("ACCOUNT_TOTALS"))
                .andExpect(jsonPath("$.figures.parameters.from").value("2026-01-01"))
                .andExpect(jsonPath("$.figures.parameters.to").value("2026-02-28"))
                .andExpect(jsonPath("$.figures.rows[0].accountCode").value("1000"))
                .andExpect(jsonPath("$.figures.rows[0].debitMinor").value(10_000))
                .andExpect(jsonPath("$.figures.rows[0].creditMinor").value(2_500))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("99999");
        assertThat(model.only().contextChunks()).allSatisfy(chunk -> {
            assertThat(chunk.kind()).isEqualTo(ModelContextKind.HELP);
            assertThat(chunk.text()).doesNotContain("10000").doesNotContain("Maintenance Income");
        });

        model.answers("Open Accounts, then Reports, then Trial balance [1].");
        ask(treasurer, TOTALS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ANSWERED"))
                .andExpect(jsonPath("$.answer").value(Matchers.startsWith("Open Accounts")))
                .andExpect(jsonPath("$.citations[0].sourceRef").value("help/read-the-trial-balance"))
                .andExpect(jsonPath("$.citations[1].sourceKind").value("QUERY"))
                .andExpect(jsonPath("$.citations[1].template").value("ACCOUNT_TOTALS"))
                .andExpect(jsonPath("$.citations[1].parameters.to").value("2026-02-28"))
                .andExpect(jsonPath("$.figures.rows.length()").value(3));

        // No source the model may see answers this one: figures alone, with no model call.
        int calls = model.requests.size();
        ask(treasurer, "Monthly income and expenditure from 2026-01-01 to 2026-02-28")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FIGURES"))
                .andExpect(jsonPath("$.answer").doesNotExist())
                .andExpect(jsonPath("$.figures.template").value("MONTHLY_INCOME_AND_EXPENSE"))
                .andExpect(jsonPath("$.figures.rows[0].month").value("2026-01"))
                .andExpect(jsonPath("$.figures.rows[0].incomeMinor").value(10_000))
                .andExpect(jsonPath("$.citations[0].sourceKind").value("QUERY"));
        assertThat(model.requests).hasSize(calls);

        assertThat(owner.queryForList("SELECT template, outcome FROM copilot_query_log WHERE tenant_id = ? ORDER BY recorded_at",
                society)).extracting(row -> row.get("template") + " " + row.get("outcome"))
                .containsExactly("ACCOUNT_TOTALS ANSWERED", "ACCOUNT_TOTALS ANSWERED", "MONTHLY_INCOME_AND_EXPENSE ANSWERED");

        // A member whose roles may not run the template gets no figures and runs no query.
        ask(fixtures.member(society, "OWNER"), "Monthly income and expenditure from 2026-01-01 to 2026-02-28")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABSTAINED"))
                .andExpect(jsonPath("$.figures").doesNotExist());
        assertThat(owner.queryForObject("SELECT count(*) FROM copilot_query_log WHERE tenant_id = ?", Integer.class,
                society)).isEqualTo(3);
    }

    @Test
    void aRoleDowngradeNarrowsTheNextAnswer() throws Exception {
        UUID society = societyWithLedger();
        Member member = fixtures.member(society, "TREASURER");
        String question = "Monthly income and expenditure from 2026-01-01 to 2026-02-28";
        ask(member, question).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FIGURES"));

        owner.update("UPDATE society_membership SET roles = '[\"OWNER\"]'::jsonb, authorization_version = 2 WHERE id = ?",
                member.membershipId());

        mockMvc.perform(post("/api/v1/copilot/answers").with(fixtures.asOf(member, 1, "TREASURER"))
                        .contentType("application/json").content(jsonMapper.writeValueAsString(Map.of("question", question))))
                .andExpect(status().is4xxClientError());
        ask(member, question)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABSTAINED"))
                .andExpect(jsonPath("$.figures").doesNotExist());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void noQuestionOrModelTextReachesLogsMetricsOrTheAccessLog(CapturedOutput output) throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        String question = "PRIVATE-QUESTION-7781 how do I approve a new member";
        model.answers("PRIVATE-ANSWER-QZ approve the request [1].");
        ask(member, question).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ANSWERED"));
        model.behaviour = request -> CompletableFuture.completedFuture(
                new GenerationFailure(GenerationFailure.Reason.BAD_RESPONSE, "fixed operator sentence"));
        ask(member, question).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FALLBACK"));

        assertThat(output.getAll()).doesNotContain("PRIVATE-QUESTION").doesNotContain("PRIVATE-ANSWER")
                .doesNotContain("approve the request");
        for (Meter meter : meters.getMeters()) {
            assertThat(meter.getId().toString()).doesNotContain("PRIVATE").doesNotContain("approve");
        }
        assertThat(meters.find("societix.copilot.answer").tag("status", "answered").timer()).isNotNull();
        assertThat(meters.find("societix.copilot.answer").tag("reason", "model_bad_response").timer()).isNotNull();
        assertThat(owner.queryForList("SELECT purpose FROM access_log WHERE tenant_id = ?", String.class, member.tenant()))
                .hasSize(2).allSatisfy(purpose -> assertThat(purpose).isEqualTo("Copilot answer"));
    }

    /**
     * A stage that the deadline cut off: the answer took most of the 2.5 s (so the stage really was held up)
     * and was built by the deadline, with a small margin for scheduling; the whole request, filters and
     * JSON included, adds little to it.
     */
    private static void assertWithinDeadline(JsonNode answer, Duration wall) {
        long elapsed = answer.get("timing").get("elapsedMillis").asLong();
        assertThat(answer.get("timing").get("deadlineMillis").asLong()).isEqualTo(2500);
        assertThat(elapsed).isBetween(2000L, 2550L);
        assertThat(wall).isLessThan(Duration.ofMillis(3000));
    }

    /**
     * Runs {@code work} while another transaction holds {@code table} in ACCESS EXCLUSIVE mode. The server
     * ends the holder after 6 s idle, so a stage that ignored its deadline fails the test instead of
     * waiting for ever on a lock this thread would release only afterwards.
     */
    private <T> T whileLocked(String table, Callable<T> work) throws Exception {
        return whileHolding("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE", work);
    }

    /** Runs {@code work} while another transaction holds the lock {@code lockSql} takes, ended as above. */
    private <T> T whileHolding(String lockSql, Callable<T> work) throws Exception {
        try (Connection lock = ownerDataSource.getConnection()) {
            lock.setAutoCommit(false);
            try (Statement statement = lock.createStatement()) {
                statement.execute("SET LOCAL idle_in_transaction_session_timeout = '6s'");
                statement.execute(lockSql);
            }
            try {
                return work.call();
            } finally {
                try {
                    lock.rollback();
                } catch (SQLException ended) {
                    // The server already ended the holder; the work's own failure says why.
                }
            }
        }
    }

    /** Lock requests on {@code table} still waiting, from any session. */
    private int waitingFor(String table) {
        return owner.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted AND relation = ?::regclass",
                Integer.class, table);
    }

    private void named(Member member, String name) {
        fixtures.inTenant(member.tenant(), () -> jdbcTemplate.update(
                "UPDATE society_membership SET display_name = ? WHERE id = ?", name, member.membershipId()));
    }

    private void worker(Member requester, String name) {
        fixtures.inTenant(requester.tenant(), () -> jdbcTemplate.update("""
                INSERT INTO worker (tenant_id, id, kind, display_name, status, requested_by)
                VALUES (?, ?, 'DAILY_HELP', ?, 'PENDING_APPROVAL', ?)
                """, requester.tenant(), UUID.randomUUID(), name, requester.membershipId()));
    }

    /** A visitor checked in at the gate {@code ago}, with the name the guard recorded. */
    private void visitor(UUID society, UUID unit, String name, Duration ago) {
        UUID entryPoint = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID visit = UUID.randomUUID();
        fixtures.inTenant(society, () -> {
            jdbcTemplate.update("INSERT INTO gate_entry_point (tenant_id, id, name, kind) VALUES (?, ?, ?, 'PEDESTRIAN')",
                    society, entryPoint, "Gate " + entryPoint);
            jdbcTemplate.update("INSERT INTO gate_device VALUES (?, ?, ?, decode(repeat('00', 32), 'hex'))",
                    society, device, entryPoint);
            jdbcTemplate.update("""
                    INSERT INTO gate_visit (tenant_id, id, unit_id, category, entry_point_id, state, created_by_device_id)
                    VALUES (?, ?, ?, 'GUEST', ?, 'ARRIVED', ?)
                    """, society, visit, unit, entryPoint, device);
            return jdbcTemplate.update("""
                    INSERT INTO gate_operation (tenant_id, operation_id, visit_id, unit_id, routing_version, kind,
                                                received_at, captured_by, device_id, visitor_name, hlc)
                    VALUES (?, ?, ?, ?, repeat('a', 64), 'CHECK_IN', clock_timestamp() - make_interval(secs => ?),
                            ?, ?, ?, '1')
                    """, society, UUID.randomUUID().toString(), visit, unit, (double) ago.toSeconds(),
                    UUID.randomUUID(), device, name);
        });
    }

    private UUID unit(UUID society, String blockName, String label) {
        UUID block = UUID.randomUUID();
        UUID unit = UUID.randomUUID();
        fixtures.inTenant(society, () -> {
            jdbcTemplate.update("INSERT INTO society_block (tenant_id, id, name, kind) VALUES (?, ?, ?, 'TOWER')",
                    society, block, blockName);
            return jdbcTemplate.update("INSERT INTO society_unit (tenant_id, id, block_id, unit_label) VALUES (?, ?, ?, ?)",
                    society, unit, block, label);
        });
        return unit;
    }

    private ResultActions ask(Member member, String question) throws Exception {
        return mockMvc.perform(post("/api/v1/copilot/answers").with(fixtures.as(member))
                .contentType("application/json")
                .content(jsonMapper.writeValueAsString(Map.of("question", question))));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private UUID sinkingFundSource(UUID society) {
        return knowledge.indexSocietySource(society, KnowledgeSourceKind.LEDGER, "ledger/resolution-" + UUID.randomUUID(),
                "General body resolution",
                "Sinking fund resolution: the general body agreed to use the sinking fund for the lift renovation.",
                LocalDate.of(2026, 3, 31));
    }

    /** A society with January income of 10,000 paise into the bank and a February expense of 2,500. */
    private UUID societyWithLedger() {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                "Answer Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MANUAL")).getId();
        fixtures.inTenant(society, () -> {
            long period = jdbcTemplate.queryForObject("INSERT INTO accounting_period (tenant_id, starts_on, ends_on) "
                    + "VALUES (?, DATE '2025-04-01', DATE '2026-03-31') RETURNING id", Long.class, society);
            long bank = account(society, "1000", "Bank", "ASSET", "D");
            long income = account(society, "4000", "Maintenance Income", "INCOME", "C");
            long expense = account(society, "5000", "Security Expense", "EXPENSE", "D");
            journal(society, period, LocalDate.of(2026, 1, 15), bank, income, 10_000);
            journal(society, period, LocalDate.of(2026, 2, 15), expense, bank, 2_500);
            return null;
        });
        return society;
    }

    private long account(UUID society, String code, String name, String type, String side) {
        return jdbcTemplate.queryForObject("""
                WITH inserted AS (
                    INSERT INTO ledger_account (tenant_id, code, name, type, normal_side) VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (tenant_id, code) DO NOTHING RETURNING id
                )
                SELECT id FROM inserted
                UNION ALL SELECT id FROM ledger_account WHERE tenant_id = ? AND code = ?
                LIMIT 1
                """, Long.class, society, code, name, type, side, society, code);
    }

    private void journal(UUID society, long period, LocalDate date, long debit, long credit, long amount) {
        UUID transaction = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO ledger_transaction (id, tenant_id, txn_date, description, source_type, source_ref,
                                                idempotency_key, period_id, posted_by)
                VALUES (?, ?, ?, 'SOC-181 test posting', 'TEST', ?, ?, ?, 'test')
                """, transaction, society, date, transaction.toString(), transaction.toString(), period);
        jdbcTemplate.update("INSERT INTO ledger_entry (tenant_id, txn_id, account_id, debit_minor, credit_minor) "
                + "VALUES (?, ?, ?, ?, 0)", society, transaction, debit, amount);
        jdbcTemplate.update("INSERT INTO ledger_entry (tenant_id, txn_id, account_id, debit_minor, credit_minor) "
                + "VALUES (?, ?, ?, 0, ?)", society, transaction, credit, amount);
    }

    private static GenerationResult result(String text) {
        return new GenerationResult(text, 40, 12, Duration.ofMillis(5), "fake", "fake-model");
    }

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    /** A scripted stand-in for the model router: it records each request and answers as told. */
    static final class FakeModel implements TextGenerator {

        final List<GenerationRequest> requests = new CopyOnWriteArrayList<>();
        volatile Function<GenerationRequest, CompletableFuture<GenerationOutcome>> behaviour;

        @Override
        public CompletableFuture<GenerationOutcome> generate(GenerationRequest request) {
            requests.add(request);
            return behaviour.apply(request);
        }

        void reset() {
            requests.clear();
            behaviour = request -> CompletableFuture.completedFuture(
                    new GenerationFailure(GenerationFailure.Reason.DISABLED, "not scripted"));
        }

        void answers(String text) {
            behaviour = request -> CompletableFuture.completedFuture(result(text));
        }

        /** A model that never answers, breaking the port's own promise, so only the caller's wait ends it. */
        void hangs() {
            behaviour = request -> new CompletableFuture<>();
        }

        GenerationRequest only() {
            assertThat(requests).hasSize(1);
            return requests.get(0);
        }
    }

    /** The local hashing embedder, which a test can make hang until released, ignoring interrupts. */
    static final class StickyEmbedder implements KnowledgeEmbedder {

        private final HashingKnowledgeEmbedder delegate = new HashingKnowledgeEmbedder();
        private volatile CountDownLatch stuck;

        @Override
        public String model() {
            return delegate.model();
        }

        @Override
        public float[] embed(String text) {
            CountDownLatch latch = stuck;
            while (latch != null && latch.getCount() > 0) {
                try {
                    latch.await();
                } catch (InterruptedException ignored) {
                    // A stuck provider call does not stop when interrupted either.
                }
            }
            return delegate.embed(text);
        }

        void stick() {
            stuck = new CountDownLatch(1);
        }

        void release() {
            CountDownLatch latch = stuck;
            stuck = null;
            if (latch != null) {
                latch.countDown();
            }
        }
    }

    /**
     * The society directory, which a test can make fail as a database outage would. Not final, and switched
     * through a method, because the inherited {@code @Repository} gets it proxied.
     */
    static class FailableDirectory extends MaskingDirectoryRepository {

        private volatile boolean failing;

        FailableDirectory(JdbcTemplate jdbcTemplate) {
            super(jdbcTemplate);
        }

        @Override
        public PersonalDataMasker.Directory read(UUID societyId) {
            if (failing) {
                throw new org.springframework.dao.DataAccessResourceFailureException("directory unavailable");
            }
            return super.read(societyId);
        }

        void failing(boolean failing) {
            this.failing = failing;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeModelConfiguration {

        @Bean
        @Primary
        FailableDirectory failableMaskingDirectory(JdbcTemplate jdbcTemplate) {
            return new FailableDirectory(jdbcTemplate);
        }

        @Bean
        @Primary
        FakeModel fakeTextGenerator() {
            return new FakeModel();
        }

        @Bean
        @Primary
        StickyEmbedder stickyKnowledgeEmbedder() {
            return new StickyEmbedder();
        }
    }
}
