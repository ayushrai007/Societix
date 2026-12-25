package com.societix.copilot.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.copilot.domain.GenerationContextChunk;
import com.societix.copilot.domain.GenerationFailure;
import com.societix.copilot.domain.GenerationFailure.Reason;
import com.societix.copilot.domain.GenerationOutcome;
import com.societix.copilot.domain.GenerationRequest;
import com.societix.copilot.domain.GenerationResult;
import com.societix.copilot.domain.ModelContextKind;
import com.societix.copilot.internal.FakeGemini.Reply;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class ModelRouterTest {

    private static final String KEY_VARIABLE = "TEST_GEMINI_KEY";
    private static final String KEY = "test-key-never-logged";
    private static final String PROMPT = "PRIVATE-QUESTION-flat-B1204-owes";
    private static final String SYSTEM = "PRIVATE-SYSTEM-instructions";
    private static final String CHUNK = "PRIVATE-HELP-article-text";

    private final JsonMapper json = JsonMapper.builder().build();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final Map<String, String> environment = new HashMap<>(Map.of(KEY_VARIABLE, KEY));
    private FakeGemini gemini;
    private ModelRouter router;

    @BeforeEach
    void start() throws Exception {
        gemini = new FakeGemini();
    }

    @AfterEach
    void stop() {
        if (router != null) {
            router.close();
        }
        gemini.close();
    }

    @Test
    void parsesTextAndTokensAndSendsTheConfiguredRequest() throws Exception {
        gemini.replies((model, n) -> Reply.ok("Open Billing, then Dues.", 120, 30));
        router = router(Map.of(
                "use-cases.answers.max-output-tokens", "512",
                "use-cases.answers.thinking-level", "minimal"));

        GenerationOutcome outcome = generate(new GenerationRequest("answers", SYSTEM,
                List.of(new GenerationContextChunk(ModelContextKind.HELP, "help/billing@3", CHUNK)), PROMPT, 2000));

        GenerationResult result = (GenerationResult) outcome;
        assertThat(result.text()).isEqualTo("Open Billing, then Dues.");
        assertThat(result.tokensIn()).isEqualTo(120);
        assertThat(result.tokensOut()).isEqualTo(32);
        assertThat(result.provider()).isEqualTo("gemini");
        assertThat(result.model()).isEqualTo("gemini-a");
        assertThat(result.latency()).isPositive();

        FakeGemini.Received received = gemini.received().getFirst();
        assertThat(received.query()).isNull();
        assertThat(received.headers().get("X-goog-api-key")).containsExactly(KEY);
        JsonNode body = json.readTree(received.body());
        assertThat(body.path("systemInstruction").path("parts").get(0).path("text").asString()).isEqualTo(SYSTEM);
        JsonNode parts = body.path("contents").get(0).path("parts");
        assertThat(parts.get(0).path("text").asString()).isEqualTo("Source HELP help/billing@3:\n" + CHUNK);
        assertThat(parts.get(1).path("text").asString()).isEqualTo(PROMPT);
        // The request asked for 2000 tokens; the configured cap of 512 wins.
        assertThat(body.path("generationConfig").path("maxOutputTokens").asInt()).isEqualTo(512);
        assertThat(body.path("generationConfig").path("thinkingConfig").path("thinkingLevel").asString())
                .isEqualTo("minimal");
        assertThat(meters.get(ModelMetrics.TOKENS).tag("direction", "in").counter().count()).isEqualTo(120);
        assertThat(meters.get(ModelMetrics.GENERATION).tag("outcome", "success").tag("model", "gemini-a")
                .timer().count()).isEqualTo(1);
    }

    @Test
    void aTimeoutFallsBackToTheNextModel() throws Exception {
        gemini.replies((model, n) -> model.equals("gemini-a") ? Reply.hanging() : Reply.ok("from b", 5, 5));
        router = router(Map.of(
                "use-cases.answers.timeout", "PT0.3S",
                "use-cases.answers.retries", "0",
                "use-cases.answers.fallbacks[0].model", "gemini-b"));

        GenerationOutcome outcome = generate(request());

        assertThat(outcome).isInstanceOfSatisfying(GenerationResult.class,
                result -> assertThat(result.model()).isEqualTo("gemini-b"));
        assertThat(gemini.calls("gemini-a")).isEqualTo(1);
        assertThat(meters.get(ModelMetrics.CALL).tag("model", "gemini-a").tag("outcome", "timeout").timer().count())
                .isEqualTo(1);
    }

    @Test
    void a429IsRetriedWithBackoffThenFallsBack() throws Exception {
        gemini.replies((model, n) -> model.equals("gemini-a")
                ? new Reply(429, "{\"error\":{\"status\":\"RESOURCE_EXHAUSTED\"}}", Map.of("Retry-After", "0"), false)
                : Reply.ok("from b", 5, 5));
        router = router(Map.of(
                "use-cases.answers.retries", "2",
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.fallbacks[0].model", "gemini-b"));

        GenerationOutcome outcome = generate(request());

        assertThat(outcome).isInstanceOf(GenerationResult.class);
        assertThat(gemini.calls("gemini-a")).isEqualTo(3);
        assertThat(gemini.calls("gemini-b")).isEqualTo(1);
    }

    @Test
    void aClientErrorIsNotRetried() throws Exception {
        gemini.replies((model, n) -> Reply.status(400, "{}"));
        router = router(Map.of("use-cases.answers.retries", "3"));

        GenerationOutcome outcome = generate(request());

        assertThat(outcome).isEqualTo(new GenerationFailure(Reason.BAD_RESPONSE, "Gemini refused the request (400)"));
        assertThat(((GenerationFailure) outcome).tryAgainLater()).isFalse();
        assertThat(gemini.calls("gemini-a")).isEqualTo(1);
    }

    @Test
    void whenEveryModelFailsTheCallerGetsAClearFailureWithinTheDeadline() throws Exception {
        gemini.replies((model, n) -> Reply.status(503, "{}"));
        router = router(Map.of(
                "use-cases.answers.deadline", "PT1S",
                "use-cases.answers.retries", "1",
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.fallbacks[0].model", "gemini-b"));

        long started = System.nanoTime();
        GenerationFailure failure = (GenerationFailure) generate(request());

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
        assertThat(failure.reason()).isEqualTo(Reason.UNAVAILABLE);
        assertThat(failure.tryAgainLater()).isTrue();
        assertThat(gemini.calls("gemini-a")).isEqualTo(2);
        assertThat(gemini.calls("gemini-b")).isEqualTo(2);
    }

    @Test
    void aHangingProviderNeverOutlivesTheDeadline() throws Exception {
        gemini.replies((model, n) -> Reply.hanging());
        router = router(Map.of(
                "use-cases.answers.deadline", "PT0.5S",
                "use-cases.answers.timeout", "PT30S",
                "use-cases.answers.fallbacks[0].model", "gemini-b"));

        long started = System.nanoTime();
        GenerationFailure failure = (GenerationFailure) generate(request());

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(900));
        assertThat(failure.reason()).isEqualTo(Reason.TIMEOUT);
        assertThat(failure.tryAgainLater()).isTrue();
    }

    @Test
    void theConcurrencyLimitIsEnforcedPerModel() throws Exception {
        gemini.replies((model, n) -> n == 1 ? Reply.hanging() : Reply.ok("second", 1, 1));
        router = router(Map.of(
                "use-cases.answers.concurrency", "1",
                "use-cases.answers.acquire-wait", "PT0S",
                "use-cases.answers.timeout", "PT5S",
                "use-cases.answers.retries", "0"));

        CompletableFuture<GenerationOutcome> first = router.generate(request());
        waitFor(() -> gemini.calls("gemini-a") == 1);
        GenerationOutcome second = router.generate(request()).get(2, TimeUnit.SECONDS);

        assertThat(second).isInstanceOfSatisfying(GenerationFailure.class, failure -> {
            assertThat(failure.reason()).isEqualTo(Reason.RATE_LIMITED);
            assertThat(failure.tryAgainLater()).isTrue();
        });
        assertThat(gemini.calls("gemini-a")).isEqualTo(1);
        assertThat(meters.get(ModelMetrics.CALL).tag("outcome", "busy").timer().count()).isEqualTo(1);
        gemini.release();
        first.get(5, TimeUnit.SECONDS);
        // The permit is back: the next call goes through.
        assertThat(router.generate(request()).get(5, TimeUnit.SECONDS)).isInstanceOf(GenerationResult.class);
    }

    @Test
    void theGuardRefusesLedgerContextWithoutAnyNetworkCall() throws Exception {
        router = router(Map.of());

        GenerationOutcome outcome = generate(new GenerationRequest("answers", SYSTEM, List.of(
                new GenerationContextChunk(ModelContextKind.HELP, "help/1", CHUNK),
                new GenerationContextChunk(ModelContextKind.LEDGER, "ledger/9", "balance 5000")), PROMPT, null));

        assertThat(outcome).isInstanceOfSatisfying(GenerationFailure.class, failure -> {
            assertThat(failure.reason()).isEqualTo(Reason.REFUSED_BY_GUARD);
            assertThat(failure.tryAgainLater()).isFalse();
        });
        assertThat(gemini.totalCalls()).isZero();
        assertThat(meters.get(ModelMetrics.GENERATION).tag("outcome", "refused_by_guard").timer().count())
                .isEqualTo(1);
    }

    @Test
    void theGuardCanBeWidenedByConfiguration() throws Exception {
        router = router(Map.of("allowed-context-kinds", "HELP,LEDGER"));

        GenerationOutcome outcome = generate(new GenerationRequest("answers", "", List.of(
                new GenerationContextChunk(ModelContextKind.LEDGER, "ledger/9", "balance")), PROMPT, null));

        assertThat(outcome).isInstanceOf(GenerationResult.class);
        assertThat(gemini.totalCalls()).isEqualTo(1);
    }

    @Test
    void withoutAnApiKeyTheModelAbstainsAndNothingIsCalled() throws Exception {
        environment.clear();
        router = router(Map.of("use-cases.answers.fallbacks[0].model", "gemini-b"));

        GenerationOutcome outcome = generate(request());

        assertThat(outcome).isInstanceOfSatisfying(GenerationFailure.class, failure -> {
            assertThat(failure.reason()).isEqualTo(Reason.DISABLED);
            assertThat(failure.tryAgainLater()).isFalse();
        });
        assertThat(gemini.totalCalls()).isZero();
    }

    @Test
    void aDisabledFallbackDoesNotHideWhyTheFirstModelFailed() throws Exception {
        gemini.replies((model, n) -> Reply.status(503, "{}"));
        router = router(Map.of(
                "use-cases.answers.retries", "0",
                "use-cases.answers.fallbacks[0].provider", "none"));

        GenerationFailure failure = (GenerationFailure) generate(request());

        assertThat(failure.reason()).isEqualTo(Reason.UNAVAILABLE);
    }

    @Test
    void anUnknownUseCaseIsAProgrammingError() {
        router = router(Map.of());

        assertThatThrownBy(() -> router.generate(new GenerationRequest("unknown", "", List.of(), PROMPT, null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void noPromptOrResponseTextReachesLogsMetricsOrToString(CapturedOutput output) throws Exception {
        String echoed = "{\"error\":{\"message\":\"echo " + PROMPT + " " + SYSTEM + " " + KEY + "\"}}";
        gemini.replies((model, n) -> switch (model) {
            case "gemini-a" -> Reply.status(500, echoed);
            case "gemini-b" -> Reply.status(403, echoed);
            default -> Reply.ok("PRIVATE-ANSWER-text", 3, 3);
        });
        router = router(Map.of(
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.fallbacks[0].model", "gemini-b",
                "use-cases.answers.fallbacks[1].model", "gemini-c"));
        GenerationRequest request = new GenerationRequest("answers", SYSTEM,
                List.of(new GenerationContextChunk(ModelContextKind.HELP, "help/1", CHUNK)), PROMPT, null);

        GenerationResult result = (GenerationResult) generate(request);

        StringBuilder everything = new StringBuilder(output.getAll()).append(request).append(result);
        for (Meter meter : meters.getMeters()) {
            everything.append(meter.getId());
        }
        assertThat(everything.toString())
                .doesNotContain(PROMPT, SYSTEM, CHUNK, KEY, "PRIVATE-ANSWER-text")
                .contains("gemini-a", "gemini-c");
    }

    @Test
    void settingsThatCouldNeverWorkFailStartup() {
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.endpoint", "http://example.com")))
                .hasMessageContaining("https");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.provider", "openai")))
                .hasMessageContaining("provider");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.model", "../admin")))
                .hasMessageContaining("model");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.path", "/v1/locations/{region}/x")))
                .hasMessageContaining("{region}");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.thinking-level", "extreme")))
                .hasMessageContaining("thinking-level");
    }

    @Test
    void backoffDoublesUpToItsCapAndHonoursRetryAfterWithinIt() {
        ModelTarget target = ModelTarget.resolve("answers", ModelProperties.Target.DEFAULTS);

        assertThat(ModelRouter.backoff(target, 0, Duration.ZERO)).isEqualTo(Duration.ofMillis(200));
        assertThat(ModelRouter.backoff(target, 2, Duration.ZERO)).isEqualTo(Duration.ofMillis(800));
        assertThat(ModelRouter.backoff(target, 9, Duration.ZERO)).isEqualTo(Duration.ofSeconds(2));
        assertThat(ModelRouter.backoff(target, 0, Duration.ofSeconds(1))).isEqualTo(Duration.ofSeconds(1));
        assertThat(ModelRouter.backoff(target, 0, Duration.ofSeconds(60))).isEqualTo(Duration.ofSeconds(2));
    }

    private GenerationRequest request() {
        return new GenerationRequest("answers", SYSTEM, List.of(), PROMPT, null);
    }

    private GenerationOutcome generate(GenerationRequest request) throws Exception {
        return router.generate(request).get(5, TimeUnit.SECONDS);
    }

    private ModelRouter router(Map<String, String> overrides) {
        Map<String, String> settings = new HashMap<>(Map.of(
                "use-cases.answers.endpoint", gemini.endpoint(),
                "use-cases.answers.model", "gemini-a",
                "use-cases.answers.api-key-variable", KEY_VARIABLE,
                "use-cases.answers.deadline", "PT3S",
                "use-cases.answers.backoff", "PT0.01S"));
        settings.putAll(overrides);
        Map<String, String> prefixed = new HashMap<>();
        settings.forEach((name, value) -> prefixed.put("societix.copilot.models." + name, value));
        ModelProperties properties = new Binder(new MapConfigurationPropertySource(prefixed))
                .bind("societix.copilot.models", Bindable.of(ModelProperties.class))
                .orElseThrow(() -> new IllegalStateException("not bound"));
        return ModelConfiguration.router(properties, environment::get, meters, json);
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
