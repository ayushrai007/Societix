package com.societix.copilot.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.societix.copilot.data.KnowledgeRepository;
import com.societix.copilot.data.MaskingDirectoryRepository;
import com.societix.copilot.domain.GenerationOutcome;
import com.societix.copilot.domain.GenerationRequest;
import com.societix.copilot.domain.GenerationResult;
import com.societix.copilot.domain.KnowledgeEmbedder;
import com.societix.copilot.domain.KnowledgeHit;
import com.societix.copilot.domain.KnowledgeSourceKind;
import com.societix.copilot.domain.ModelContextKind;
import com.societix.copilot.domain.PersonalDataMasker;
import com.societix.copilot.domain.QueryTemplate;
import com.societix.copilot.domain.TextGenerator;
import com.societix.platform.accesslog.AccessLog;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-181: the answer service's own rules, with its collaborators replaced. The guard-widened path (LEDGER
 * context and figures sent to the model) runs only here: it is off in the application and every IT.
 */
class CopilotAnswerServiceTest {

    private static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-000000000181");
    private static final UUID IDENTITY = UUID.fromString("00000000-0000-4000-8000-000000000182");
    private static final String TOTALS = "Debit and credit totals for each account from 2026-01-01 to 2026-02-28";

    private final KnowledgeIndexService knowledge = mock(KnowledgeIndexService.class);
    private final CopilotQueryService queries = mock(CopilotQueryService.class);
    private final AnswerRateLimiter limiter = mock(AnswerRateLimiter.class);
    private final AccessLog accessLog = mock(AccessLog.class);
    private final BusinessCalendar calendar = mock(BusinessCalendar.class);
    private final StatementTimeout statementTimeout = mock(StatementTimeout.class);
    private final MaskingDirectoryRepository directory = mock(MaskingDirectoryRepository.class);
    private final FakeModel model = new FakeModel();

    @BeforeEach
    void collaborators() {
        when(limiter.allow(any(), anyInt())).thenReturn(true);
        when(calendar.today(TENANT)).thenReturn(LocalDate.of(2026, 12, 26));
        when(directory.read(TENANT)).thenReturn(new PersonalDataMasker.Directory(List.of("Rohit Sharma"),
                List.of(new PersonalDataMasker.Unit("1204", "Tower B", null)), List.of()));
        when(queries.templates(any())).thenReturn(List.of(QueryTemplate.values()));
        when(queries.run(eq(TENANT), eq(IDENTITY), any(), anyString(), any())).thenReturn(new CopilotQueryService.Answer(
                QueryTemplate.ACCOUNT_TOTALS,
                List.of(Map.of("accountCode", "1000", "accountName", "Bank", "accountType", "ASSET",
                        "debitMinor", 10_000, "creditMinor", 2_500)),
                false));
    }

    @Test
    void withLedgerAllowedTheFiguresReachTheModelAsLedgerContextAndOneOfThemMayBeQuoted() {
        when(knowledge.search(eq(TENANT), any(), eq(TOTALS), anyInt(), any())).thenReturn(List.of(
                hit(KnowledgeSourceKind.LEDGER, "Quarter summary: bank reconciled.", 0.4)));
        model.behaviour = request -> answered("The bank account had debits of 10000 paise [2].");

        CopilotAnswerService.Answer answer = service(Set.of(ModelContextKind.HELP, ModelContextKind.LEDGER),
                Duration.ofSeconds(2)).answer(TENANT, IDENTITY, Set.of(Role.TREASURER), TOTALS);

        assertThat(answer.status()).isEqualTo(CopilotAnswerService.Status.ANSWERED);
        assertThat(answer.citations()).singleElement().satisfies(citation -> {
            assertThat(citation.index()).isEqualTo(2);
            assertThat(citation.sourceKind()).isEqualTo("QUERY");
            assertThat(citation.template()).isEqualTo("ACCOUNT_TOTALS");
            assertThat(citation.parameters()).containsEntry("from", "2026-01-01").containsEntry("to", "2026-02-28");
        });
        assertThat(answer.figures().rows()).singleElement().satisfies(row -> assertThat(row).containsEntry("debitMinor", 10_000));
        GenerationRequest sent = model.only();
        assertThat(sent.contextChunks()).extracting(chunk -> chunk.kind() + " " + chunk.sourceId())
                .containsExactly("LEDGER [1]", "LEDGER [2]");
        assertThat(sent.contextChunks().get(1).text()).contains("ACCOUNT_TOTALS").contains("10000");
        verify(accessLog).record(eq(TENANT), eq(IDENTITY), eq(AccessLog.Kind.COPILOT_QUERY), eq("copilot_answer"),
                eq(answer.id()), eq("Copilot answer"));
    }

    @Test
    void withHelpOnlyTheSameQuestionShowsTheFiguresWithoutAnyModelCall() {
        when(knowledge.search(eq(TENANT), any(), eq(TOTALS), anyInt(), any())).thenReturn(List.of(
                hit(KnowledgeSourceKind.LEDGER, "Quarter summary: bank reconciled.", 0.4)));
        model.behaviour = request -> answered("never used");

        CopilotAnswerService.Answer answer = service(Set.of(ModelContextKind.HELP), Duration.ofSeconds(2))
                .answer(TENANT, IDENTITY, Set.of(Role.TREASURER), TOTALS);

        assertThat(answer.status()).isEqualTo(CopilotAnswerService.Status.FIGURES);
        assertThat(answer.answer()).isNull();
        assertThat(answer.citations()).extracting(CopilotAnswerService.Citation::sourceKind).containsExactly("QUERY");
        assertThat(model.requests).isEmpty();
    }

    @Test
    void aChunkBelowTheMinimumScoreIsNeverUsed() {
        when(knowledge.search(eq(TENANT), any(), anyString(), anyInt(), any())).thenReturn(List.of(
                hit(KnowledgeSourceKind.HELP, "Open Members to approve.", 0.05)));
        model.behaviour = request -> answered("never used");

        CopilotAnswerService.Answer answer = service(Set.of(ModelContextKind.HELP), Duration.ofSeconds(2))
                .answer(TENANT, IDENTITY, Set.of(Role.OWNER), "how do I approve someone");

        assertThat(answer.status()).isEqualTo(CopilotAnswerService.Status.ABSTAINED);
        assertThat(answer.reason()).isEqualTo(CopilotAnswerService.Reason.NO_SOURCES);
        assertThat(answer.citations()).isEmpty();
        assertThat(model.requests).isEmpty();
        verify(queries, never()).run(any(), any(), any(), anyString(), any());
    }

    @Test
    void whenRetrievalReturnsTooLateForTheModelTheModelIsNotCalled() {
        when(knowledge.search(eq(TENANT), any(), anyString(), anyInt(), any())).thenAnswer(invocation -> {
            Thread.sleep(250);
            return List.of(hit(KnowledgeSourceKind.HELP, "Open Members to approve.", 0.5));
        });
        model.behaviour = request -> answered("never used");

        CopilotAnswerService.Answer answer = service(Set.of(ModelContextKind.HELP), Duration.ofMillis(300))
                .answer(TENANT, IDENTITY, Set.of(Role.OWNER), "how do I approve someone");

        assertThat(answer.status()).isEqualTo(CopilotAnswerService.Status.FALLBACK);
        assertThat(answer.reason()).isEqualTo(CopilotAnswerService.Reason.DEADLINE);
        assertThat(answer.citations()).extracting(CopilotAnswerService.Citation::excerpt)
                .containsExactly("Open Members to approve.");
        assertThat(model.requests).isEmpty();
    }

    @Test
    void aSlowEmbeddingIsCutOffAtTheDeadlineAndAnswersWithoutTheModelOrTheSafeQuery() {
        KnowledgeRepository repository = mock(KnowledgeRepository.class);
        CountDownLatch release = new CountDownLatch(1);
        KnowledgeEmbedder stuck = new KnowledgeEmbedder() {
            @Override
            public String model() {
                return "stuck";
            }

            @Override
            public float[] embed(String text) {
                try {
                    release.await(); // ignores the deadline; only the caller's wait can end it
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return new float[KnowledgeEmbedder.DIMENSION];
            }
        };
        KnowledgeIndexService realKnowledge = new KnowledgeIndexService(mock(TenantSql.class), repository, stuck,
                statementTimeout, new NoTransactions());
        model.behaviour = request -> answered("never used");
        try {
            long begun = System.nanoTime();
            CopilotAnswerService.Answer answer = service(realKnowledge, Set.of(ModelContextKind.HELP),
                    Duration.ofMillis(300)).answer(TENANT, IDENTITY, Set.of(Role.TREASURER), TOTALS);
            Duration wall = Duration.ofNanos(System.nanoTime() - begun);

            assertThat(answer.status()).isEqualTo(CopilotAnswerService.Status.FALLBACK);
            assertThat(answer.reason()).isEqualTo(CopilotAnswerService.Reason.DEADLINE);
            assertThat(answer.citations()).isEmpty();
            assertThat(answer.figures()).isNull();
            // Cut off at the deadline minus the 50 ms reserve, not when the embedder returns.
            assertThat(answer.elapsed()).isBetween(Duration.ofMillis(200), Duration.ofMillis(300));
            assertThat(wall).isLessThan(Duration.ofMillis(400));
            assertThat(model.requests).isEmpty();
            verify(queries, never()).run(any(), any(), any(), anyString(), any());
            verify(repository, never()).search(any(), any(), anyInt());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aSafeQueryCancelledByTheServerAtTheDeadlineAnswersWithThePassagesAndWithoutTheModel() {
        when(knowledge.search(eq(TENANT), any(), eq(TOTALS), anyInt(), any())).thenReturn(List.of(
                hit(KnowledgeSourceKind.HELP, "Open Accounts, then Reports.", 0.4)));
        when(queries.run(eq(TENANT), eq(IDENTITY), any(), anyString(), any())).thenAnswer(invocation -> {
            // What PostgreSQL does when statement_timeout expires: the statement fails as cancelled.
            Deadline deadline = invocation.getArgument(4);
            Thread.sleep(deadline.remaining().toMillis());
            throw new DataAccessResourceFailureException("cancelled",
                    new SQLException("canceling statement due to statement timeout", "57014"));
        });
        model.behaviour = request -> answered("never used");

        long begun = System.nanoTime();
        CopilotAnswerService.Answer answer = service(Set.of(ModelContextKind.HELP), Duration.ofMillis(300))
                .answer(TENANT, IDENTITY, Set.of(Role.TREASURER), TOTALS);
        Duration wall = Duration.ofNanos(System.nanoTime() - begun);

        assertThat(answer.status()).isEqualTo(CopilotAnswerService.Status.FALLBACK);
        assertThat(answer.reason()).isEqualTo(CopilotAnswerService.Reason.DEADLINE);
        assertThat(answer.citations()).extracting(CopilotAnswerService.Citation::excerpt)
                .containsExactly("Open Accounts, then Reports.");
        assertThat(answer.figures()).isNull();
        assertThat(answer.elapsed()).isBetween(Duration.ofMillis(200), Duration.ofMillis(300));
        assertThat(wall).isLessThan(Duration.ofMillis(400));
        assertThat(model.requests).isEmpty();
    }

    @Test
    void eachDatabaseStageGetsTheDeadlineMinusTheReserveAndAnyOtherFailureIsNotHidden() {
        when(knowledge.search(eq(TENANT), any(), eq(TOTALS), anyInt(), any())).thenReturn(List.of());
        when(queries.run(eq(TENANT), eq(IDENTITY), any(), anyString(), any()))
                .thenThrow(new DataAccessResourceFailureException("database down"));
        CopilotAnswerService service = service(Set.of(ModelContextKind.HELP), Duration.ofSeconds(2));

        long before = System.nanoTime();
        assertThatThrownBy(() -> service.answer(TENANT, IDENTITY, Set.of(Role.TREASURER), TOTALS))
                .isInstanceOf(DataAccessResourceFailureException.class);

        ArgumentCaptor<Deadline> searched = ArgumentCaptor.forClass(Deadline.class);
        ArgumentCaptor<Deadline> queried = ArgumentCaptor.forClass(Deadline.class);
        verify(knowledge).search(eq(TENANT), any(), eq(TOTALS), anyInt(), searched.capture());
        verify(queries).run(eq(TENANT), eq(IDENTITY), any(), anyString(), queried.capture());
        // The same deadline bounds the access-log row and the society's date for the period words.
        verify(statementTimeout, times(2)).limit(queried.getValue());
        assertThat(searched.getValue()).isEqualTo(queried.getValue());
        // 2 s deadline minus the 50 ms reserve, counted from when the answer started.
        assertThat(searched.getValue().nanoTime() - before)
                .isBetween(Duration.ofMillis(1950).toNanos(), Duration.ofMillis(1950).toNanos() + Duration.ofMillis(200).toNanos());
    }

    @Test
    void theModelGetsOnlyTheMaskedQuestionAndTheMemberSeesTheirOwnWordsBack() {
        String question = "How do I approve Rohit Sharma of Tower B 1204, phone 98765 43210?";
        when(knowledge.search(eq(TENANT), any(), eq(question), anyInt(), any())).thenReturn(List.of(
                hit(KnowledgeSourceKind.HELP, "Open Members, then Pending requests.", 0.4)));
        model.behaviour = request -> answered(
                "Open Members and approve [PERSON_1]; call [PHONE_1] if unsure, not [PHONE_2] [1].");

        CopilotAnswerService.Answer answer = service(Set.of(ModelContextKind.HELP), Duration.ofSeconds(2))
                .answer(TENANT, IDENTITY, Set.of(Role.SECRETARY), question);

        GenerationRequest sent = model.only();
        assertThat(sent.userText()).isEqualTo("How do I approve [PERSON_1] of [UNIT_1], phone [PHONE_1]?");
        assertThat(sent.systemPrompt()).isEqualTo(CopilotAnswerService.SYSTEM_PROMPT).contains("[PERSON_1]");
        // The model never receives the member's words for a placeholder, in any part of the request.
        assertThat(sent.toString()).doesNotContain("Rohit").doesNotContain("Sharma").doesNotContain("1204")
                .doesNotContain("98765");
        // The number check read the raw reply: had the phone been put back first, its digits would be a
        // number in no source, and the answer a fallback. [PHONE_2] was not in the question and stays.
        assertThat(answer.status()).isEqualTo(CopilotAnswerService.Status.ANSWERED);
        assertThat(answer.answer()).isEqualTo(
                "Open Members and approve Rohit Sharma; call 98765 43210 if unsure, not [PHONE_2] [1].");
        // The directory is read under the same deadline as the other stages: the access-log row, the
        // society's date and the directory each get it.
        ArgumentCaptor<Deadline> searched = ArgumentCaptor.forClass(Deadline.class);
        verify(knowledge).search(eq(TENANT), any(), eq(question), anyInt(), searched.capture());
        verify(statementTimeout, times(3)).limit(searched.getValue());
        verify(directory).read(TENANT);
    }

    @Test
    void aQuestionThatCannotBeMaskedIsNeverSentToTheModel() {
        when(knowledge.search(eq(TENANT), any(), anyString(), anyInt(), any())).thenReturn(List.of(
                hit(KnowledgeSourceKind.HELP, "Open Members to approve.", 0.5)));
        model.behaviour = request -> answered("never used [1].");
        CopilotAnswerService service = service(Set.of(ModelContextKind.HELP), Duration.ofSeconds(2));

        for (RuntimeException failure : List.<RuntimeException>of(new DataAccessResourceFailureException("database down"),
                new IllegalStateException("masker broke"))) {
            doThrow(failure).when(directory).read(TENANT);
            CopilotAnswerService.Answer answer = service.answer(TENANT, IDENTITY, Set.of(Role.OWNER),
                    "how do I approve Rohit Sharma");
            assertThat(answer.status()).isEqualTo(CopilotAnswerService.Status.FALLBACK);
            assertThat(answer.reason()).isEqualTo(CopilotAnswerService.Reason.MASKING_UNAVAILABLE);
            assertThat(answer.answer()).isNull();
            assertThat(answer.citations()).extracting(CopilotAnswerService.Citation::excerpt)
                    .containsExactly("Open Members to approve.");
        }

        // A directory read the deadline cut off is the deadline's fallback, with no figures.
        doThrow(new QueryTimeoutException("cancelled")).when(directory).read(TENANT);
        CopilotAnswerService.Answer late = service.answer(TENANT, IDENTITY, Set.of(Role.TREASURER), TOTALS);
        assertThat(late.status()).isEqualTo(CopilotAnswerService.Status.FALLBACK);
        assertThat(late.reason()).isEqualTo(CopilotAnswerService.Reason.DEADLINE);
        assertThat(late.figures()).isNull();
        assertThat(model.requests).isEmpty();
    }

    @Test
    void theRateLimitFailsClosedAndIsCheckedBeforeAnythingIsRead() {
        CopilotAnswerService service = service(Set.of(ModelContextKind.HELP), Duration.ofSeconds(2));
        when(limiter.allow(any(), anyInt())).thenReturn(false);
        assertThatThrownBy(() -> service.answer(TENANT, IDENTITY, Set.of(Role.OWNER), "how do I approve someone"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        refused -> assertThat(refused.getStatusCode().value()).isEqualTo(429));
        when(limiter.allow(any(), anyInt())).thenThrow(new QueryTimeoutException("redis down"));
        assertThatThrownBy(() -> service.answer(TENANT, IDENTITY, Set.of(Role.OWNER), "how do I approve someone"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        refused -> assertThat(refused.getStatusCode().value()).isEqualTo(503));
        verify(accessLog, never()).record(any(), any(), any(), any(), any(), any());
        verify(knowledge, never()).search(any(), any(), any(), anyInt(), any());
    }

    @Test
    void anAccessLogRowNotWrittenInTimeFailsTheQuestionBeforeAnythingIsRead() {
        CopilotAnswerService service = service(Set.of(ModelContextKind.HELP), Duration.ofSeconds(2));
        doThrow(new QueryTimeoutException("cancelled")).when(accessLog).record(any(), any(), any(), any(), any(), any());

        long before = System.nanoTime();
        assertThatThrownBy(() -> service.answer(TENANT, IDENTITY, Set.of(Role.TREASURER), TOTALS))
                .isInstanceOfSatisfying(CopilotAnswerService.AuditUnavailableException.class,
                        unavailable -> assertThat(unavailable.retryAfter()).isEqualTo(Duration.ofSeconds(1)));
        ArgumentCaptor<Deadline> audited = ArgumentCaptor.forClass(Deadline.class);
        verify(statementTimeout).limit(audited.capture());
        // The row is bounded by the answer's own deadline minus the reserve, counted from its start.
        assertThat(audited.getValue().nanoTime() - before)
                .isBetween(Duration.ofMillis(1950).toNanos(), Duration.ofMillis(2150).toNanos());
        verify(knowledge, never()).search(any(), any(), any(), anyInt(), any());
        verify(queries, never()).run(any(), any(), any(), anyString(), any());
        assertThat(model.requests).isEmpty();

        // Any other failure to write the row is not the deadline's doing and is not hidden.
        doThrow(new DataAccessResourceFailureException("database down"))
                .when(accessLog).record(any(), any(), any(), any(), any(), any());
        assertThatThrownBy(() -> service.answer(TENANT, IDENTITY, Set.of(Role.TREASURER), TOTALS))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verify(knowledge, never()).search(any(), any(), any(), anyInt(), any());
    }

    private CopilotAnswerService service(Set<ModelContextKind> allowed, Duration deadline) {
        return service(knowledge, allowed, deadline);
    }

    private CopilotAnswerService service(KnowledgeIndexService knowledge, Set<ModelContextKind> allowed,
                                         Duration deadline) {
        ModelProperties models = new ModelProperties(allowed, false, false, 8, Duration.ofSeconds(2), Map.of());
        AnswerProperties settings = new AnswerProperties(deadline, Duration.ofMillis(50), Duration.ofMillis(100), 4,
                0.1, 20);
        QuestionMasking masking = new QuestionMasking(directory, mock(TenantSql.class), statementTimeout,
                new NoTransactions());
        return new CopilotAnswerService(knowledge, queries, model, masking, models, settings, limiter, accessLog,
                mock(TenantSql.class), new NoTransactions(), statementTimeout, calendar, JsonMapper.builder().build(),
                new SimpleMeterRegistry());
    }

    private static KnowledgeHit hit(KnowledgeSourceKind kind, String excerpt, double score) {
        return new KnowledgeHit(7, 0, kind, UUID.randomUUID(), "ref/" + kind, "Title", 1, LocalDate.of(2026, 3, 31),
                excerpt, score);
    }

    private static CompletableFuture<GenerationOutcome> answered(String text) {
        return CompletableFuture.completedFuture(
                new GenerationResult(text, 10, 5, Duration.ofMillis(3), "fake", "fake-model"));
    }

    private static final class FakeModel implements TextGenerator {
        final List<GenerationRequest> requests = new CopyOnWriteArrayList<>();
        Function<GenerationRequest, CompletableFuture<GenerationOutcome>> behaviour;

        @Override
        public CompletableFuture<GenerationOutcome> generate(GenerationRequest request) {
            requests.add(request);
            return behaviour.apply(request);
        }

        GenerationRequest only() {
            assertThat(requests).hasSize(1);
            return requests.get(0);
        }
    }

    private static final class NoTransactions implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {}

        @Override
        public void rollback(TransactionStatus status) {}
    }
}
