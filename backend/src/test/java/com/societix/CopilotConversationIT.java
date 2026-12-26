package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.copilot.domain.GenerationRequest;
import com.societix.copilot.internal.CopilotTurnExecutor;
import com.societix.copilot.internal.CopilotTurnSweeper;
import com.societix.copilot.internal.CopilotTurnWorker;
import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-181 part 3: copilot conversations (AI-02) and ticket drafts (AI-03). The model is the scripted
 * fake of {@link CopilotAnswerIT}; no test calls a live model or AWS. Turns are answered on an executor
 * the test controls, so a test can hold a turn between its {@code 202} and its answer.
 *
 * <ul>
 *   <li>a turn is accepted with 202 and answered asynchronously by the {@code /answers} engine, masked
 *       for personal data, with the member's own words in the stored reply, both stored encrypted and the
 *       masked question never stored; one access-log row per turn —
 *       {@link #aTurnIsAcceptedThenAnsweredByTheAnswerEngineAndOnlyWhatTheMemberSawIsStoredEncrypted()}</li>
 *   <li>a retry with the same clientMessageId makes no second turn; other text with it is 409; the id is
 *       unique per conversation — {@link #theSameClientMessageIdIsOneTurnPerConversation()}</li>
 *   <li>only the asker can read their conversation; another society's rows are invisible and cannot be
 *       changed (RLS) — {@link #onlyTheAskerCanReadOrAddToTheirConversation()},
 *       {@link #anotherSocietyCanNeitherReadNorChangeConversationRows()}</li>
 *   <li>who may hold a conversation — {@link #onlyMembersWhoMayAskMayHoldAConversation()}</li>
 *   <li>history is paged — {@link #historyIsPagedOldestFirstAfterASequenceNumber()}</li>
 *   <li>a role downgrade mid-conversation narrows the next answer at once (AI-04 item 5) —
 *       {@link #aRoleChangeBeforeATurnIsAnsweredStopsItAndTheNextTurnIsNarrowed()}</li>
 *   <li>a lost hand-off or an audit row not written in time is retried by the sweep, and two workers
 *       never answer one turn twice — {@link #aTurnWhoseHandOffWasLostIsAnsweredOnceByTheSweep()},
 *       {@link #aTurnWhoseAccessLogRowCannotBeWrittenIsTriedAgainAndThenAnswered()}</li>
 *   <li>a turn has one access-log row however often it is tried, kept by the database: after a worker dies
 *       with the row committed, and with two workers writing it at the same moment —
 *       {@link #aTurnReclaimedAfterItsAccessLogRowWasCommittedStillHasOneRow()},
 *       {@link #twoWorkersAuditingOneTurnAtTheSameMomentWriteOneRow()},
 *       {@link #theDatabaseRefusesASecondAccessLogRowForATurn()}</li>
 *   <li>a ticket draft is suggested from the member's question only, and only their confirmation raises
 *       a ticket, once — {@link #aTicketDraftIsRaisedOnlyWhenTheMemberConfirmsIt()},
 *       {@link #ticketDraftsBelongToTheirMemberAndFollowTheirLifecycle()}</li>
 *   <li>retention: an expired conversation is deleted with its messages and drafts and audited, the
 *       ticket stays — {@link #theRetentionJobDeletesExpiredConversationsAndKeepsTheirTickets()}</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "societix.outbox.poller.enabled=false",
        "societix.copilot.conversations.sweep.delay-ms=3600000",
        "societix.copilot.conversations.max-attempts=3"})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, CopilotConversationIT.Fakes.class})
class CopilotConversationIT {

    private static final String HOW_TO = "How do I approve a new member?";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate owner;
    private final DataSource ownerDataSource;
    private final JsonMapper jsonMapper;
    private final CopilotAnswerIT.FakeModel model;
    private final ControlledExecutor executor;
    private final CopilotTurnSweeper sweeper;
    private final CopilotTurnWorker worker;
    private final DueWorkJob retention;

    @Autowired
    CopilotConversationIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                          JsonMapper jsonMapper, PlatformTransactionManager transactionManager, Flyway flyway,
                          CopilotAnswerIT.FakeModel model, ControlledExecutor executor, CopilotTurnSweeper sweeper,
                          CopilotTurnWorker worker, List<DueWorkJob> jobs) {
        this.mockMvc = mockMvc;
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.ownerDataSource = flyway.getConfiguration().getDataSource();
        this.owner = new JdbcTemplate(ownerDataSource);
        this.jsonMapper = jsonMapper;
        this.model = model;
        this.executor = executor;
        this.sweeper = sweeper;
        this.worker = worker;
        this.retention = jobs.stream().filter(job -> job.jobKey().equals("copilot.conversation-retention"))
                .findFirst().orElseThrow();
    }

    @BeforeEach
    void reset() {
        model.reset();
        executor.free();
    }

    @Test
    void aTurnIsAcceptedThenAnsweredByTheAnswerEngineAndOnlyWhatTheMemberSawIsStoredEncrypted() throws Exception {
        UUID society = fixtures.society();
        Member member = fixtures.member(society, "OWNER");
        named(fixtures.member(society, "OWNER"), "Rohit Sharma");
        model.answers("Open Members and approve [PERSON_1] if the details match [1].");
        UUID conversation = start(member);

        String question = "How do I approve a new member? Rohit Sharma, 98765 43210";
        executor.hold();
        JsonNode turn = read(send(member, conversation, question, UUID.randomUUID())
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location",
                        "/api/v1/copilot/conversations/" + conversation + "/messages?after=1"))
                .andExpect(jsonPath("$.author").value("USER"))
                .andExpect(jsonPath("$.seq").value(1))
                .andExpect(jsonPath("$.text").value(question))
                .andExpect(jsonPath("$.turnStatus").value("PENDING")));
        // Accepted, not answered: the model has not been called yet.
        assertThat(model.requests).isEmpty();
        assertThat(executor.runHeld()).isEqualTo(1);

        JsonNode history = read(messages(member, conversation, 0).andExpect(status().isOk()));
        assertThat(history.get("items")).hasSize(2);
        assertThat(history.get("nextAfter").isNull()).isTrue();
        JsonNode asked = history.get("items").get(0);
        JsonNode reply = history.get("items").get(1);
        assertThat(asked.get("turnStatus").stringValue()).isEqualTo("DONE");
        assertThat(asked.get("text").stringValue()).isEqualTo(question);
        assertThat(reply.get("author").stringValue()).isEqualTo("ASSISTANT");
        assertThat(reply.get("seq").asInt()).isEqualTo(2);
        assertThat(reply.get("replyTo").stringValue()).isEqualTo(turn.get("id").stringValue());
        assertThat(reply.get("status").stringValue()).isEqualTo("ANSWERED");
        // The member sees their own words where the model kept a placeholder.
        assertThat(reply.get("text").stringValue()).isEqualTo("Open Members and approve Rohit Sharma if the details match [1].");
        assertThat(reply.get("citations").get(0).get("sourceRef").stringValue()).isEqualTo("help/approve-a-member");

        // The model got the masked question only.
        GenerationRequest sent = model.only();
        assertThat(sent.userText()).isEqualTo("How do I approve a new member? [PERSON_1], [PHONE_1]");

        // Stored: ciphertext only, of what the member typed and saw; the masked question nowhere.
        List<Map<String, Object>> rows = owner.queryForList(
                "SELECT body_enc, citations::text AS citations FROM copilot_message WHERE tenant_id = ? ORDER BY seq",
                society);
        assertThat(rows).hasSize(2).allSatisfy(row -> {
            String stored = new String((byte[]) row.get("body_enc"), StandardCharsets.ISO_8859_1);
            assertThat(stored).doesNotContain("Rohit").doesNotContain("98765").doesNotContain("approve")
                    .doesNotContain("PERSON_1");
        });
        assertThat(owner.queryForObject("SELECT count(*) FROM copilot_message WHERE tenant_id = ? AND "
                + "(citations::text LIKE '%Rohit%' OR citations::text LIKE '%PERSON_%')", Integer.class, society)).isZero();
        // One access-log row for the turn, naming it.
        assertThat(owner.queryForList("SELECT subject_type, subject_id FROM access_log WHERE tenant_id = ?", society))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("subject_type")).isEqualTo("copilot_message");
                    assertThat(row.get("subject_id").toString()).isEqualTo(turn.get("id").stringValue());
                });
        // The conversation is kept for 30 days after its last message.
        assertThat(owner.queryForObject("SELECT delete_after - last_message_at FROM copilot_conversation WHERE id = ?",
                String.class, conversation)).startsWith("30 days");
    }

    @Test
    void theSameClientMessageIdIsOneTurnPerConversation() throws Exception {
        Member member = fixtures.member(fixtures.society(), "TENANT");
        model.answers("Open Members [1].");
        UUID conversation = start(member);
        UUID clientMessageId = UUID.randomUUID();
        executor.hold();

        String first = send(member, conversation, HOW_TO, clientMessageId).andExpect(status().isAccepted())
                .andExpect(header().doesNotExist("Idempotent-Replayed"))
                .andReturn().getResponse().getContentAsString();
        String again = send(member, conversation, HOW_TO, clientMessageId).andExpect(status().isAccepted())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andReturn().getResponse().getContentAsString();
        assertThat(read(again).get("id")).isEqualTo(read(first).get("id"));
        send(member, conversation, "How do I raise a ticket?", clientMessageId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        assertThat(executor.runHeld()).isEqualTo(1);
        // A retry after the answer still returns the one turn, now done, and asks nothing again.
        send(member, conversation, HOW_TO, clientMessageId).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.turnStatus").value("DONE"));
        assertThat(model.requests).hasSize(1);
        assertThat(fixtures.count(member.tenant(), "copilot_message", "conversation_id = ?", conversation)).isEqualTo(2);

        // The id is the client's per conversation: the same id in another conversation is a new turn.
        UUID other = start(member);
        send(member, other, HOW_TO, clientMessageId).andExpect(status().isAccepted())
                .andExpect(header().doesNotExist("Idempotent-Replayed"));
        assertThat(executor.runHeld()).isEqualTo(1);
        assertThat(model.requests).hasSize(2);

        // Validation.
        send(member, conversation, "x", UUID.randomUUID()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-COPILOT-MESSAGE"));
        mockMvc.perform(post("/api/v1/copilot/conversations/" + conversation + "/messages").with(fixtures.as(member))
                        .contentType("application/json").content("{\"text\":\"" + HOW_TO + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-COPILOT-MESSAGE"));
    }

    @Test
    void onlyTheAskerCanReadOrAddToTheirConversation() throws Exception {
        UUID society = fixtures.society();
        Member asker = fixtures.member(society, "OWNER");
        Member neighbour = fixtures.member(society, "SECRETARY");
        Member elsewhere = fixtures.member(fixtures.society(), "SECRETARY");
        model.answers("Open Members [1].");
        UUID conversation = start(asker);
        executor.hold();
        send(asker, conversation, HOW_TO, UUID.randomUUID()).andExpect(status().isAccepted());
        executor.runHeld();

        for (Member stranger : List.of(neighbour, elsewhere)) {
            messages(stranger, conversation, 0).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-COPILOT-CONVERSATION"));
            send(stranger, conversation, HOW_TO, UUID.randomUUID()).andExpect(status().isNotFound());
            mockMvc.perform(post("/api/v1/copilot/conversations/" + conversation + "/ticket-drafts")
                            .with(fixtures.as(stranger)).contentType("application/json")
                            .content("{\"messageId\":\"" + UUID.randomUUID() + "\"}"))
                    .andExpect(status().isNotFound());
        }
        assertThat(executor.runHeld()).isZero();
        assertThat(model.requests).hasSize(1);
        messages(asker, conversation, 0).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2));
    }

    @Test
    void anotherSocietyCanNeitherReadNorChangeConversationRows() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        UUID societyB = fixtures.society();
        model.answers("Open Members [1].");
        UUID conversation = start(member);
        executor.hold();
        send(member, conversation, HOW_TO, UUID.randomUUID()).andExpect(status().isAccepted());
        executor.runHeld();

        for (String table : List.of("copilot_conversation", "copilot_message")) {
            assertThat(fixtures.count(member.tenant(), table, "tenant_id = ?", member.tenant())).isPositive();
            assertThat(fixtures.count(societyB, table, "tenant_id = ?", member.tenant())).isZero();
            assertThat(fixtures.count(null, table, "true")).isZero();
        }
        assertThat(fixtures.inTenant(societyB, () -> jdbcTemplate.update(
                "UPDATE copilot_conversation SET delete_after = now() WHERE id = ?", conversation))).isZero();
        assertThat(fixtures.inTenant(societyB, () -> jdbcTemplate.update(
                "DELETE FROM copilot_message WHERE conversation_id = ?", conversation))).isZero();
        assertThat(fixtures.count(member.tenant(), "copilot_message", "conversation_id = ?", conversation)).isEqualTo(2);
    }

    @Test
    void onlyMembersWhoMayAskMayHoldAConversation() throws Exception {
        UUID society = fixtures.society();
        for (String role : List.of("FACILITY_MANAGER", "ACCOUNTANT")) {
            Member staff = fixtures.memberOfType(society, "STAFF", role);
            mockMvc.perform(post("/api/v1/copilot/conversations").with(fixtures.as(staff))
                            .header("Idempotency-Key", UUID.randomUUID().toString()))
                    .andExpect(status().isForbidden());
        }
        Member auditor = fixtures.member(society, "AUDITOR");
        UUID key = UUID.randomUUID();
        String first = mockMvc.perform(post("/api/v1/copilot/conversations").with(fixtures.as(auditor))
                        .header("Idempotency-Key", key.toString()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        // The same Idempotency-Key starts no second conversation.
        String again = mockMvc.perform(post("/api/v1/copilot/conversations").with(fixtures.as(auditor))
                        .header("Idempotency-Key", key.toString()))
                .andExpect(status().isCreated()).andExpect(header().string("Idempotent-Replayed", "true"))
                .andReturn().getResponse().getContentAsString();
        assertThat(read(again).get("id")).isEqualTo(read(first).get("id"));
        assertThat(fixtures.count(society, "copilot_conversation", "membership_id = ?", auditor.membershipId()))
                .isEqualTo(1);
        // An auditor may ask, but drafts no ticket: auditors raise none.
        mockMvc.perform(post("/api/v1/copilot/conversations/" + read(first).get("id").stringValue() + "/ticket-drafts")
                        .with(fixtures.as(auditor)).contentType("application/json")
                        .content("{\"messageId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void historyIsPagedOldestFirstAfterASequenceNumber() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.answers("Open Members [1].");
        UUID conversation = start(member);
        executor.hold();
        for (int turn = 0; turn < 3; turn++) {
            send(member, conversation, HOW_TO + " (" + turn + ")", UUID.randomUUID()).andExpect(status().isAccepted());
            executor.runHeld();
        }
        JsonNode page = read(mockMvc.perform(get("/api/v1/copilot/conversations/" + conversation + "/messages")
                        .param("limit", "4").with(fixtures.as(member)))
                .andExpect(status().isOk()));
        assertThat(seqs(page)).containsExactly(1, 2, 3, 4);
        assertThat(page.get("nextAfter").asInt()).isEqualTo(4);
        JsonNode rest = read(mockMvc.perform(get("/api/v1/copilot/conversations/" + conversation + "/messages")
                        .param("after", "4").param("limit", "4").with(fixtures.as(member)))
                .andExpect(status().isOk()));
        assertThat(seqs(rest)).containsExactly(5, 6);
        assertThat(rest.get("nextAfter").isNull()).isTrue();
        mockMvc.perform(get("/api/v1/copilot/conversations/" + conversation + "/messages").param("limit", "101")
                .with(fixtures.as(member))).andExpect(status().isBadRequest());
    }

    @Test
    void aRoleChangeBeforeATurnIsAnsweredStopsItAndTheNextTurnIsNarrowed() throws Exception {
        UUID society = societyWithLedger();
        Member member = fixtures.member(society, "TREASURER");
        String question = "Monthly income and expenditure from 2026-01-01 to 2026-02-28";
        UUID conversation = start(member);
        executor.hold();
        send(member, conversation, question, UUID.randomUUID()).andExpect(status().isAccepted());
        executor.runHeld();
        JsonNode treasurer = read(messages(member, conversation, 1)).get("items").get(0);
        assertThat(treasurer.get("status").stringValue()).isEqualTo("FIGURES");
        assertThat(treasurer.get("figures").get("template").stringValue()).isEqualTo("MONTHLY_INCOME_AND_EXPENSE");

        // Sent with the treasurer's token; the role is taken away before the turn is answered.
        send(member, conversation, question, UUID.randomUUID()).andExpect(status().isAccepted());
        owner.update("UPDATE society_membership SET roles = '[\"OWNER\"]'::jsonb, authorization_version = 2 WHERE id = ?",
                member.membershipId());
        int logged = owner.queryForObject("SELECT count(*) FROM access_log WHERE tenant_id = ?", Integer.class, society);
        executor.runHeld();
        JsonNode stopped = read(messages(member, conversation, 3)).get("items").get(0);
        assertThat(stopped.get("status").stringValue()).isEqualTo("FALLBACK");
        assertThat(stopped.get("reason").stringValue()).isEqualTo("ACCESS_CHANGED");
        assertThat(stopped.get("figures").isNull()).isTrue();
        // Nothing was read for it: no access-log row, no query run.
        assertThat(owner.queryForObject("SELECT count(*) FROM access_log WHERE tenant_id = ?", Integer.class, society))
                .isEqualTo(logged);

        // The old token is refused; the new one's turn is narrowed at once: an owner gets no figures.
        mockMvc.perform(post("/api/v1/copilot/conversations/" + conversation + "/messages")
                        .with(fixtures.asOf(member, 1, "TREASURER")).contentType("application/json")
                        .content(json(Map.of("text", question, "clientMessageId", UUID.randomUUID()))))
                .andExpect(status().is4xxClientError());
        send(member, conversation, question, UUID.randomUUID()).andExpect(status().isAccepted());
        executor.runHeld();
        JsonNode narrowed = read(messages(member, conversation, 5)).get("items").get(0);
        assertThat(narrowed.get("figures").isNull()).isTrue();
        assertThat(narrowed.path("reason").toString()).doesNotContain("ACCESS_CHANGED");
    }

    @Test
    void aTurnWhoseHandOffWasLostIsAnsweredOnceByTheSweep() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.answers("Open Members [1].");
        UUID conversation = start(member);
        executor.hold();
        JsonNode turn = read(send(member, conversation, HOW_TO, UUID.randomUUID()).andExpect(status().isAccepted()));
        // The first hand-off is held as if lost; its grace runs out and the sweep hands the turn over again.
        owner.update("UPDATE copilot_message SET lease_until = now() - interval '1 second' WHERE id = ?::uuid",
                turn.get("id").stringValue());
        sweeper.sweep();
        // Both hand-offs run; only one claims the turn and answers it.
        assertThat(executor.runHeld()).isEqualTo(2);
        assertThat(model.requests).hasSize(1);
        assertThat(read(messages(member, conversation, 0)).get("items")).hasSize(2);
        sweeper.sweep();
        assertThat(executor.runHeld()).isZero();

        // Without holding, a turn is answered right after its transaction commits.
        executor.free();
        send(member, conversation, HOW_TO + " now", UUID.randomUUID()).andExpect(status().isAccepted());
        assertThat(awaitItems(member, conversation, 4)).hasSize(4);
    }

    @Test
    void aTurnWhoseAccessLogRowCannotBeWrittenIsTriedAgainAndThenAnswered() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.answers("Open Members [1].");
        UUID conversation = start(member);
        executor.hold();
        JsonNode turn = read(send(member, conversation, HOW_TO, UUID.randomUUID()).andExpect(status().isAccepted()));
        UUID id = UUID.fromString(turn.get("id").stringValue());

        whileLocked("access_log", () -> executor.runHeld());
        assertThat(model.requests).isEmpty();
        assertThat(owner.queryForMap("SELECT turn_status, attempts FROM copilot_message WHERE id = ?", id))
                .containsEntry("turn_status", "PENDING").containsEntry("attempts", 1);

        owner.update("UPDATE copilot_message SET lease_until = now() - interval '1 second' WHERE id = ?", id);
        sweeper.sweep();
        executor.runHeld();
        JsonNode reply = read(messages(member, conversation, 1)).get("items").get(0);
        assertThat(reply.get("status").stringValue()).isEqualTo("ANSWERED");
        assertThat(model.requests).hasSize(1);

        // Out of tries: the turn is answered as unavailable, with nothing read.
        JsonNode stuck = read(send(member, conversation, HOW_TO + " again", UUID.randomUUID())
                .andExpect(status().isAccepted()));
        owner.update("UPDATE copilot_message SET attempts = 3, lease_until = now() - interval '1 second' WHERE id = ?::uuid",
                stuck.get("id").stringValue());
        sweeper.sweep();
        executor.runHeld();
        JsonNode unavailable = read(messages(member, conversation, 3)).get("items").get(0);
        assertThat(unavailable.get("status").stringValue()).isEqualTo("FALLBACK");
        assertThat(unavailable.get("reason").stringValue()).isEqualTo("UNAVAILABLE");
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void aTurnReclaimedAfterItsAccessLogRowWasCommittedStillHasOneRow() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        UUID conversation = start(member);
        executor.hold();
        UUID turn = UUID.fromString(read(send(member, conversation, HOW_TO, UUID.randomUUID())
                .andExpect(status().isAccepted())).get("id").stringValue());

        // The worker dies in the model call, after the access-log row was committed: an Error passes every
        // handler, so nothing gives the turn back and its claim is left to run out, as in a restart.
        model.behaviour = request -> {
            throw new WorkerDied();
        };
        assertThatThrownBy(executor::runHeld).isInstanceOf(WorkerDied.class);
        assertThat(owner.queryForMap("SELECT turn_status, attempts FROM copilot_message WHERE id = ?", turn))
                .containsEntry("turn_status", "PROCESSING").containsEntry("attempts", 1);
        Map<String, Object> first = accessLogRow(member.tenant(), turn);

        // Its lease runs out, and the sweep has another worker take the turn over and answer it.
        model.answers("Open Members [1].");
        expireLease(turn);
        sweeper.sweep();
        assertThat(executor.runHeld()).isEqualTo(1);
        JsonNode items = read(messages(member, conversation, 0)).get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(1).get("status").stringValue()).isEqualTo("ANSWERED");
        assertThat(owner.queryForMap("SELECT turn_status, attempts FROM copilot_message WHERE id = ?", turn))
                .containsEntry("turn_status", "DONE").containsEntry("attempts", 2);

        // Still the first try's row, unchanged, and the day's digest counts it once.
        assertThat(accessLogRow(member.tenant(), turn)).isEqualTo(first);
        assertThat(owner.queryForObject("SELECT entry_count FROM access_log_day_digest(?, now() - interval '1 hour', "
                + "now() + interval '1 hour')", Integer.class, member.tenant())).isEqualTo(1);
    }

    @Test
    void twoWorkersAuditingOneTurnAtTheSameMomentWriteOneRow() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        model.answers("Open Members [1].");
        UUID conversation = start(member);
        executor.hold();
        UUID turn = UUID.fromString(read(send(member, conversation, HOW_TO, UUID.randomUUID())
                .andExpect(status().isAccepted())).get("id").stringValue());

        // With access_log locked, the first worker claims the turn and stops at its audit row; its claim
        // runs out, a second worker takes the turn over and stops at the same row. Then both go on.
        List<Thread> workers = new ArrayList<>();
        whileLocked("access_log", () -> {
            workers.add(Thread.ofVirtual().start(() -> worker.process(member.tenant(), turn)));
            awaitAccessLogWriters(1);
            expireLease(turn);
            workers.add(Thread.ofVirtual().start(() -> worker.process(member.tenant(), turn)));
            awaitAccessLogWriters(2);
            return null;
        });
        for (Thread thread : workers) {
            assertThat(thread.join(Duration.ofSeconds(10))).isTrue();
        }

        accessLogRow(member.tenant(), turn);
        // Only the worker that still held the turn answered it.
        assertThat(owner.queryForMap("SELECT turn_status, attempts FROM copilot_message WHERE id = ?", turn))
                .containsEntry("turn_status", "DONE").containsEntry("attempts", 2);
        JsonNode items = read(messages(member, conversation, 0)).get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(1).get("status").stringValue()).isEqualTo("ANSWERED");
    }

    @Test
    void theDatabaseRefusesASecondAccessLogRowForATurn() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        UUID otherSociety = fixtures.society();
        UUID turn = UUID.randomUUID();
        insertAccess(member.tenant(), "COPILOT_QUERY", "copilot_message", turn);
        assertThatThrownBy(() -> insertAccess(member.tenant(), "COPILOT_QUERY", "copilot_message", turn))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("access_log_one_row_per_copilot_turn");
        // Only a turn's own row is limited: another society's, and every other access, may repeat.
        insertAccess(otherSociety, "COPILOT_QUERY", "copilot_message", turn);
        UUID phone = UUID.randomUUID();
        insertAccess(member.tenant(), "PHONE_REVEAL", "society_membership", phone);
        insertAccess(member.tenant(), "PHONE_REVEAL", "society_membership", phone);
        assertThat(fixtures.count(member.tenant(), "access_log", "true")).isEqualTo(3);
    }

    @Test
    void aTicketDraftIsRaisedOnlyWhenTheMemberConfirmsIt() throws Exception {
        UUID society = fixtures.society();
        Member member = fixtures.member(society, "OWNER");
        model.answers("NO_ANSWER");
        UUID conversation = start(member);
        executor.hold();
        String question = "The kitchen tap in B-1204 is leaking since Monday. Who fixes it?";
        JsonNode turn = read(send(member, conversation, question, UUID.randomUUID()).andExpect(status().isAccepted()));
        String messageId = turn.get("id").stringValue();

        // Not until the question is answered.
        draft(member, conversation, messageId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-COPILOT-TICKET-DRAFT"));
        executor.runHeld();
        JsonNode reply = read(messages(member, conversation, 1)).get("items").get(0);
        assertThat(reply.get("status").stringValue()).isEqualTo("ABSTAINED");
        assertThat(reply.get("handoff").stringValue()).isEqualTo("ASK_THE_COMMITTEE");

        JsonNode draft = read(draft(member, conversation, messageId).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.title").value("The kitchen tap in B-1204 is leaking since Monday."))
                .andExpect(jsonPath("$.description").value(question))
                .andExpect(jsonPath("$.category").value("MAINTENANCE"))
                .andExpect(jsonPath("$.categories[0]").value("MAINTENANCE"))
                .andExpect(jsonPath("$.ticketId").doesNotExist()));
        String draftId = draft.get("id").stringValue();
        // Asking again returns the same draft, and a draft alone raises nothing.
        draft(member, conversation, messageId).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(draftId));
        assertThat(fixtures.count(society, "ticket", "true")).isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM copilot_ticket_draft WHERE id = ?::uuid "
                + "AND (position(convert_to('leaking', 'UTF8') IN title_enc) > 0 "
                + "OR position(convert_to('leaking', 'UTF8') IN description_enc) > 0)", Integer.class, draftId)).isZero();

        String body = json(Map.of("title", "Kitchen tap leaking in B-1204", "description",
                "The kitchen tap is leaking since Monday.", "category", "MAINTENANCE"));
        JsonNode confirmed = read(confirm(member, draftId, body).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.title").doesNotExist()));
        UUID ticket = UUID.fromString(confirmed.get("ticketId").stringValue());
        Map<String, Object> raised = fixtures.inTenant(society, () -> jdbcTemplate.queryForMap(
                "SELECT title, description, category, raised_by_membership_id FROM ticket WHERE id = ?", ticket));
        assertThat(raised).containsEntry("title", "Kitchen tap leaking in B-1204")
                .containsEntry("description", "The kitchen tap is leaking since Monday.")
                .containsEntry("category", "MAINTENANCE")
                .containsEntry("raised_by_membership_id", member.membershipId());
        assertThat(fixtures.count(society, "outbox", "event_type = 'helpdesk.ticket.raised' AND payload->>'ticketId' = ?",
                ticket.toString())).isEqualTo(1);
        // The draft's copy of the text is gone; confirming again raises nothing more.
        assertThat(owner.queryForMap("SELECT title_enc, description_enc FROM copilot_ticket_draft WHERE id = ?::uuid",
                draftId)).containsEntry("title_enc", null).containsEntry("description_enc", null);
        confirm(member, draftId, body).andExpect(status().isOk()).andExpect(jsonPath("$.ticketId").value(ticket.toString()));
        assertThat(fixtures.count(society, "ticket", "true")).isEqualTo(1);
        // The member's ticket: they see it in the helpdesk, and it holds no assistant text.
        mockMvc.perform(get("/api/v1/tickets/" + ticket).with(fixtures.as(member))).andExpect(status().isOk());
    }

    @Test
    void ticketDraftsBelongToTheirMemberAndFollowTheirLifecycle() throws Exception {
        UUID society = fixtures.society();
        Member member = fixtures.member(society, "TENANT");
        Member neighbour = fixtures.member(society, "SECRETARY");
        model.answers("Open Members [1].");
        UUID conversation = start(member);
        executor.hold();
        JsonNode turn = read(send(member, conversation, "Guard at the gate was not there at night", UUID.randomUUID())
                .andExpect(status().isAccepted()));
        executor.runHeld();
        String messageId = turn.get("id").stringValue();
        JsonNode reply = read(messages(member, conversation, 1)).get("items").get(0);

        // A reply is not a question: no draft from the assistant's text.
        draft(member, conversation, reply.get("id").stringValue()).andExpect(status().isNotFound());
        JsonNode draft = read(draft(member, conversation, messageId).andExpect(status().isCreated())
                .andExpect(jsonPath("$.category").value("SECURITY")));
        String draftId = draft.get("id").stringValue();

        mockMvc.perform(get("/api/v1/copilot/ticket-drafts/" + draftId).with(fixtures.as(neighbour)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-COPILOT-TICKET-DRAFT"));
        confirm(neighbour, draftId, json(Map.of("title", "t", "description", "d", "category", "SECURITY")))
                .andExpect(status().isNotFound());
        confirm(member, draftId, json(Map.of("title", "t", "description", "d", "category", "PARKING")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-COPILOT-TICKET-DRAFT"));
        confirm(member, draftId, json(Map.of("title", " ", "description", "d", "category", "SECURITY")))
                .andExpect(status().isBadRequest());

        mockMvc.perform(delete("/api/v1/copilot/ticket-drafts/" + draftId).with(fixtures.as(member)))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/copilot/ticket-drafts/" + draftId).with(fixtures.as(member)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DISCARDED"))
                .andExpect(jsonPath("$.description").doesNotExist());
        confirm(member, draftId, json(Map.of("title", "t", "description", "d", "category", "SECURITY")))
                .andExpect(status().isConflict());
        // A discarded draft may be drafted again; once confirmed it cannot be discarded.
        String again = read(draft(member, conversation, messageId).andExpect(status().isCreated())).get("id").stringValue();
        assertThat(again).isNotEqualTo(draftId);
        confirm(member, again, json(Map.of("title", "Night guard missing", "description", "No guard at night.",
                "category", "SECURITY"))).andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/copilot/ticket-drafts/" + again).with(fixtures.as(member)))
                .andExpect(status().isConflict());
        assertThat(fixtures.count(society, "ticket", "true")).isEqualTo(1);
        // Another society sees no draft rows.
        assertThat(fixtures.count(fixtures.society(), "copilot_ticket_draft", "tenant_id = ?", society)).isZero();
    }

    @Test
    void theRetentionJobDeletesExpiredConversationsAndKeepsTheirTickets() throws Exception {
        UUID society = fixtures.society();
        Member member = fixtures.member(society, "OWNER");
        model.answers("NO_ANSWER");
        UUID expired = start(member);
        UUID kept = start(member);
        executor.hold();
        JsonNode turn = read(send(member, expired, "The lift is broken again", UUID.randomUUID())
                .andExpect(status().isAccepted()));
        send(member, kept, HOW_TO, UUID.randomUUID()).andExpect(status().isAccepted());
        executor.runHeld();
        String draftId = read(draft(member, expired, turn.get("id").stringValue()).andExpect(status().isCreated()))
                .get("id").stringValue();
        UUID ticket = UUID.fromString(read(confirm(member, draftId, json(Map.of("title", "Lift broken",
                "description", "The lift is broken again.", "category", "MAINTENANCE")))).get("ticketId").stringValue());

        owner.update("UPDATE copilot_conversation SET started_at = now() - interval '31 days', "
                + "last_message_at = now() - interval '30 days 1 minute', delete_after = now() - interval '1 minute' "
                + "WHERE id = ?", expired);
        retention.runDueWork();

        for (String table : List.of("copilot_message", "copilot_ticket_draft")) {
            assertThat(fixtures.count(society, table, "conversation_id = ?", expired)).isZero();
        }
        assertThat(fixtures.count(society, "copilot_conversation", "id = ?", expired)).isZero();
        assertThat(fixtures.count(society, "copilot_message", "conversation_id = ?", kept)).isEqualTo(2);
        assertThat(fixtures.count(society, "ticket", "id = ?", ticket)).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'DATA_DELETED' "
                + "AND resource_type = 'copilot_conversation' AND resource_id = ?", Integer.class, society, expired))
                .isEqualTo(1);
        messages(member, expired, 0).andExpect(status().isNotFound());
        // Running it again deletes nothing twice.
        retention.runDueWork();
        assertThat(owner.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'DATA_DELETED' "
                + "AND resource_type = 'copilot_conversation'", Integer.class, society)).isEqualTo(1);
    }

    // ---- helpers ----

    /** A worker that stops dead: not an Exception, so no handler sees it. */
    private static final class WorkerDied extends Error {

        WorkerDied() {
            super("the worker died", null, false, false);
        }
    }

    /** The turn's access-log row; fails unless the society has exactly that one. */
    private Map<String, Object> accessLogRow(UUID society, UUID turn) {
        List<Map<String, Object>> rows = owner.queryForList("SELECT * FROM access_log WHERE tenant_id = ?", society);
        assertThat(rows).singleElement().satisfies(row -> assertThat(row).containsEntry("kind", "COPILOT_QUERY")
                .containsEntry("subject_type", "copilot_message").containsEntry("subject_id", turn));
        return rows.getFirst();
    }

    private void insertAccess(UUID society, String kind, String subjectType, UUID subjectId) {
        fixtures.inTenant(society, () -> jdbcTemplate.update("INSERT INTO access_log (tenant_id, kind, subject_type, "
                + "subject_id, purpose, trace_id) VALUES (?, ?, ?, ?, 'test', repeat('0', 32))",
                society, kind, subjectType, subjectId));
    }

    private void expireLease(UUID turn) {
        assertThat(owner.update("UPDATE copilot_message SET lease_until = now() - interval '1 second' WHERE id = ?",
                turn)).isEqualTo(1);
    }

    /** Waits up to 2 s until {@code count} transactions wait for the lock on {@code access_log}. */
    private void awaitAccessLogWriters(int count) throws InterruptedException {
        long until = System.nanoTime() + 2_000_000_000L;
        int waiting;
        do {
            waiting = owner.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted "
                    + "AND relation = 'access_log'::regclass", Integer.class);
            if (waiting == count) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < until);
        assertThat(waiting).isEqualTo(count);
    }

    private UUID start(Member member) throws Exception {
        return UUID.fromString(read(mockMvc.perform(post("/api/v1/copilot/conversations").with(fixtures.as(member))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated())).get("id").stringValue());
    }

    private ResultActions send(Member member, UUID conversation, String text, UUID clientMessageId) throws Exception {
        return mockMvc.perform(post("/api/v1/copilot/conversations/" + conversation + "/messages")
                .with(fixtures.as(member)).contentType("application/json")
                .content(json(Map.of("text", text, "clientMessageId", clientMessageId))));
    }

    private ResultActions messages(Member member, UUID conversation, int after) throws Exception {
        MockHttpServletRequestBuilder request = get("/api/v1/copilot/conversations/" + conversation + "/messages")
                .param("after", Integer.toString(after)).with(fixtures.as(member));
        return mockMvc.perform(request);
    }

    private ResultActions draft(Member member, UUID conversation, String messageId) throws Exception {
        return mockMvc.perform(post("/api/v1/copilot/conversations/" + conversation + "/ticket-drafts")
                .with(fixtures.as(member)).contentType("application/json").content(json(Map.of("messageId", messageId))));
    }

    private ResultActions confirm(Member member, String draftId, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/copilot/ticket-drafts/" + draftId + "/confirm").with(fixtures.as(member))
                .contentType("application/json").content(body));
    }

    /** Waits up to 10 s for the conversation to hold {@code count} messages. */
    private JsonNode awaitItems(Member member, UUID conversation, int count) throws Exception {
        long until = System.nanoTime() + 10_000_000_000L;
        JsonNode items;
        do {
            items = read(messages(member, conversation, 0).andExpect(status().isOk())).get("items");
            if (items.size() >= count) {
                return items;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < until);
        return items;
    }

    private static List<Integer> seqs(JsonNode page) {
        List<Integer> seqs = new ArrayList<>();
        page.get("items").forEach(item -> seqs.add(item.get("seq").asInt()));
        return seqs;
    }

    private JsonNode read(ResultActions result) throws Exception {
        return read(result.andReturn().getResponse().getContentAsString());
    }

    private JsonNode read(String body) {
        return jsonMapper.readTree(body);
    }

    private String json(Object value) {
        return jsonMapper.writeValueAsString(value);
    }

    private void named(Member member, String name) {
        fixtures.inTenant(member.tenant(), () -> jdbcTemplate.update(
                "UPDATE society_membership SET display_name = ? WHERE id = ?", name, member.membershipId()));
    }

    /** Runs {@code work} while another transaction holds {@code table} locked; the holder ends after 6 s idle. */
    private <T> T whileLocked(String table, Callable<T> work) throws Exception {
        try (Connection lock = ownerDataSource.getConnection()) {
            lock.setAutoCommit(false);
            try (Statement statement = lock.createStatement()) {
                statement.execute("SET LOCAL idle_in_transaction_session_timeout = '6s'");
                statement.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE");
            }
            try {
                return work.call();
            } finally {
                try {
                    lock.rollback();
                } catch (SQLException ended) {
                    // The server already ended the holder.
                }
            }
        }
    }

    /** A society with January income of 10,000 paise into the bank and a February expense of 2,500. */
    private UUID societyWithLedger() {
        UUID society = onboarding.onboard(new CreateSocietyRequest(
                "Conversation Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH", "MANUAL")).getId();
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

    /**
     * Runs turns on a virtual thread at once, or holds them until the test runs them on its own thread
     * (which carries no request context), so a test can act between a turn's 202 and its answer.
     */
    static final class ControlledExecutor implements CopilotTurnExecutor {

        private final List<Runnable> held = new CopyOnWriteArrayList<>();
        private volatile boolean holding;

        @Override
        public void execute(Runnable task) {
            if (holding) {
                held.add(task);
            } else {
                Thread.ofVirtual().start(task);
            }
        }

        void hold() {
            holding = true;
        }

        /** Runs every held turn, in order, and returns how many ran. */
        int runHeld() {
            List<Runnable> tasks = List.copyOf(held);
            held.removeAll(tasks);
            tasks.forEach(Runnable::run);
            return tasks.size();
        }

        void free() {
            runHeld();
            holding = false;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fakes {

        @Bean
        @Primary
        CopilotAnswerIT.FakeModel conversationFakeModel() {
            return new CopilotAnswerIT.FakeModel();
        }

        @Bean
        @Primary
        ControlledExecutor controlledTurnExecutor() {
            return new ControlledExecutor();
        }
    }
}
