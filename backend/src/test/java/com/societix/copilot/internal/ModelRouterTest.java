package com.societix.copilot.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.offset;

import com.societix.copilot.domain.GenerationContextChunk;
import com.societix.copilot.domain.GenerationFailure;
import com.societix.copilot.domain.GenerationFailure.Reason;
import com.societix.copilot.domain.GenerationOutcome;
import com.societix.copilot.domain.GenerationRequest;
import com.societix.copilot.domain.GenerationResult;
import com.societix.copilot.domain.ModelContextKind;
import com.societix.copilot.internal.FakeBedrock.Reply;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.async.AsyncExecuteRequest;
import software.amazon.awssdk.http.async.SdkAsyncHttpClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.http.SdkHttpResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The router and the Bedrock adapter against a local fake Converse server. Nothing here calls AWS. */
@ExtendWith(OutputCaptureExtension.class)
class ModelRouterTest {

    private static final String ACCESS_KEY = "test-access-key-never-logged";
    private static final String SECRET_KEY = "test-secret-key-never-logged";
    private static final String PROMPT = "PRIVATE-QUESTION-flat-B1204-owes";
    private static final String SYSTEM = "PRIVATE-SYSTEM-instructions";
    private static final String CHUNK = "PRIVATE-HELP-article-text";
    private static final String MODEL_A = "in.test.model-a";
    private static final String MODEL_B = "in.test.model-b";
    private static final String MODEL_C = "in.test.model-c";

    private final JsonMapper json = JsonMapper.builder().build();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private AwsCredentialsProvider credentials =
            StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY));
    private FakeBedrock bedrock;
    private ModelRouter router;

    @BeforeEach
    void start() throws Exception {
        bedrock = new FakeBedrock();
    }

    @AfterEach
    void stop() {
        if (router != null) {
            router.close();
        }
        bedrock.close();
    }

    @Test
    void parsesTextAndTokensAndSendsASignedConverseRequest() throws Exception {
        bedrock.replies((model, n) -> Reply.ok("Open Billing, then Dues.", 120, 30));
        router = router(Map.of(
                "use-cases.answers.max-output-tokens", "512",
                "use-cases.answers.temperature", "0.2"));

        GenerationOutcome outcome = generate(new GenerationRequest("answers", SYSTEM,
                List.of(new GenerationContextChunk(ModelContextKind.HELP, "help/billing@3", CHUNK)), PROMPT, 2000));

        GenerationResult result = (GenerationResult) outcome;
        assertThat(result.text()).isEqualTo("Open Billing, then Dues.");
        assertThat(result.tokensIn()).isEqualTo(120);
        assertThat(result.tokensOut()).isEqualTo(30);
        assertThat(result.provider()).isEqualTo("bedrock");
        assertThat(result.model()).isEqualTo(MODEL_A);
        assertThat(result.latency()).isPositive();

        FakeBedrock.Received received = bedrock.received().getFirst();
        assertThat(received.model()).isEqualTo(MODEL_A);
        // SigV4, scoped to Mumbai and the bedrock service; the secret key itself is never sent.
        assertThat(received.headers().get("Authorization")).singleElement().asString()
                .startsWith("AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY + "/")
                .contains("/ap-south-1/bedrock/aws4_request")
                .doesNotContain(SECRET_KEY);
        JsonNode body = json.readTree(received.body());
        assertThat(body.path("system").get(0).path("text").asString()).isEqualTo(SYSTEM);
        JsonNode message = body.path("messages").get(0);
        assertThat(message.path("role").asString()).isEqualTo("user");
        assertThat(message.path("content").get(0).path("text").asString())
                .isEqualTo("Source HELP help/billing@3:\n" + CHUNK);
        assertThat(message.path("content").get(1).path("text").asString()).isEqualTo(PROMPT);
        // The request asked for 2000 tokens; the configured cap of 512 wins.
        assertThat(body.path("inferenceConfig").path("maxTokens").asInt()).isEqualTo(512);
        assertThat(body.path("inferenceConfig").path("temperature").asDouble()).isCloseTo(0.2, offset(1e-6));
        assertThat(meters.get(ModelMetrics.TOKENS).tag("direction", "in").counter().count()).isEqualTo(120);
        assertThat(meters.get(ModelMetrics.GENERATION).tag("outcome", "success").tag("model", MODEL_A)
                .timer().count()).isEqualTo(1);
    }

    @Test
    void noTemperatureIsSentUnlessConfiguredAndAnEmptySystemPromptIsLeftOut() throws Exception {
        router = router(Map.of());

        generate(new GenerationRequest("answers", "", List.of(), PROMPT, null));

        JsonNode body = json.readTree(bedrock.received().getFirst().body());
        assertThat(body.path("inferenceConfig").has("temperature")).isFalse();
        assertThat(body.has("system")).isFalse();
    }

    @Test
    void aTimeoutFallsBackToTheNextModel() throws Exception {
        bedrock.replies((model, n) -> model.equals(MODEL_A) ? Reply.hanging() : Reply.ok("from b", 5, 5));
        router = router(Map.of(
                "use-cases.answers.timeout", "PT0.3S",
                "use-cases.answers.retries", "0",
                "use-cases.answers.fallbacks[0].model", MODEL_B));

        GenerationOutcome outcome = generate(request());

        assertThat(outcome).isInstanceOfSatisfying(GenerationResult.class,
                result -> assertThat(result.model()).isEqualTo(MODEL_B));
        assertThat(bedrock.calls(MODEL_A)).isEqualTo(1);
        assertThat(meters.get(ModelMetrics.CALL).tag("model", MODEL_A).tag("outcome", "timeout").timer().count())
                .isEqualTo(1);
    }

    @Test
    void throttlingIsRetriedWithBackoffThenFallsBack() throws Exception {
        bedrock.replies((model, n) -> model.equals(MODEL_A)
                ? Reply.error(429, "ThrottlingException", "Too many requests, please wait before trying again.")
                : Reply.ok("from b", 5, 5));
        router = router(Map.of(
                "use-cases.answers.retries", "2",
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.fallbacks[0].model", MODEL_B));

        GenerationOutcome outcome = generate(request());

        assertThat(outcome).isInstanceOfSatisfying(GenerationResult.class,
                result -> assertThat(result.model()).isEqualTo(MODEL_B));
        assertThat(bedrock.calls(MODEL_A)).isEqualTo(3);
        assertThat(bedrock.calls(MODEL_B)).isEqualTo(1);
        assertThat(meters.get(ModelMetrics.CALL).tag("model", MODEL_A).tag("outcome", "rate_limited").timer()
                .count()).isEqualTo(3);
    }

    @Test
    void aRetryAfterAboveTheBackoffCapIsWaitedOutBeforeTheRetry() throws Exception {
        bedrock.replies((model, n) -> n == 1
                ? Reply.error(429, "ThrottlingException", "Too many requests").withHeader("Retry-After", "3")
                : Reply.ok("after the pause", 2, 2));
        router = router(Map.of(
                "use-cases.answers.deadline", "PT8S",
                "use-cases.answers.retries", "1",
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.backoff-max", "PT0.1S"));

        GenerationOutcome outcome = router.generate(request()).get(15, TimeUnit.SECONDS);

        assertThat(outcome).isInstanceOfSatisfying(GenerationResult.class, result -> {
            assertThat(result.model()).isEqualTo(MODEL_A);
            assertThat(result.text()).isEqualTo("after the pause");
        });
        assertThat(bedrock.calls(MODEL_A)).isEqualTo(2);
        List<FakeBedrock.Received> received = bedrock.received();
        // backoff-max is 100 ms, but the provider asked for 3 s: the retry waits the 3 s.
        assertThat(Duration.ofNanos(received.get(1).arrivedNanos() - received.get(0).arrivedNanos()))
                .isGreaterThanOrEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void aRetryAfterBeyondTheDeadlineSkipsTheRetryAndFallsBackAtOnce() throws Exception {
        String inThirtySeconds = DateTimeFormatter.RFC_1123_DATE_TIME
                .format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(30));
        List<Reply> refusals = List.of(
                Reply.error(429, "ThrottlingException", "Too many requests").withHeader("Retry-After", "30"),
                Reply.error(503, "ServiceUnavailableException", "down").withHeader("Retry-After", inThirtySeconds),
                Reply.error(429, "ThrottlingException", "Too many requests").withHeader("x-amz-retry-after", "30000"));
        AtomicInteger current = new AtomicInteger();
        bedrock.replies((model, n) -> model.equals(MODEL_A) ? refusals.get(current.get())
                : Reply.ok("from b", 5, 5));
        router = router(Map.of(
                "use-cases.answers.deadline", "PT2S",
                "use-cases.answers.retries", "2",
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.backoff-max", "PT0.1S",
                "use-cases.answers.fallbacks[0].model", MODEL_B));

        for (int i = 0; i < refusals.size(); i++) {
            current.set(i);
            int beforeA = bedrock.calls(MODEL_A);
            int beforeB = bedrock.calls(MODEL_B);
            long started = System.nanoTime();
            GenerationOutcome outcome = generate(request());
            Duration took = Duration.ofNanos(System.nanoTime() - started);

            assertThat(outcome).as("case %d", i).isInstanceOfSatisfying(GenerationResult.class,
                    result -> assertThat(result.model()).isEqualTo(MODEL_B));
            // Without the hint, the 10 ms local backoff would have retried model A twice.
            assertThat(bedrock.calls(MODEL_A) - beforeA).as("case %d attempts on A", i).isEqualTo(1);
            assertThat(bedrock.calls(MODEL_B) - beforeB).as("case %d attempts on B", i).isEqualTo(1);
            assertThat(took).as("case %d", i).isLessThan(Duration.ofSeconds(1));
        }
    }

    @Test
    void aRetryAfterBeyondTheDeadlineWithNoFallbackFailsAtOnceInsteadOfSleeping() throws Exception {
        bedrock.replies((model, n) ->
                Reply.error(429, "ThrottlingException", "Too many requests").withHeader("Retry-After", "30"));
        router = router(Map.of(
                "use-cases.answers.deadline", "PT2S",
                "use-cases.answers.retries", "2",
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.backoff-max", "PT0.1S"));

        long started = System.nanoTime();
        GenerationFailure failure = (GenerationFailure) generate(request());

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
        assertThat(failure.reason()).isEqualTo(Reason.RATE_LIMITED);
        assertThat(failure.tryAgainLater()).isTrue();
        assertThat(bedrock.calls(MODEL_A)).isEqualTo(1);
    }

    @Test
    void bedrockErrorsMapToTypedFailuresAndOnlyTransientOnesAreRetried() throws Exception {
        record Case(int status, String type, Reason reason, int calls) {}
        List<Case> cases = List.of(
                new Case(400, "ValidationException", Reason.BAD_RESPONSE, 1),
                new Case(403, "AccessDeniedException", Reason.UNAVAILABLE, 1),
                new Case(404, "ResourceNotFoundException", Reason.UNAVAILABLE, 1),
                new Case(429, "ThrottlingException", Reason.RATE_LIMITED, 3),
                new Case(408, "ModelTimeoutException", Reason.TIMEOUT, 3),
                new Case(500, "InternalServerException", Reason.UNAVAILABLE, 3),
                new Case(503, "ServiceUnavailableException", Reason.UNAVAILABLE, 3),
                new Case(502, "SomethingNewException", Reason.UNAVAILABLE, 3));
        AtomicInteger current = new AtomicInteger();
        bedrock.replies((model, n) -> {
            Case c = cases.get(current.get());
            return Reply.error(c.status(), c.type(), "detail");
        });
        router = router(Map.of("use-cases.answers.retries", "2", "use-cases.answers.backoff", "PT0.01S"));

        for (int i = 0; i < cases.size(); i++) {
            current.set(i);
            int before = bedrock.calls(MODEL_A);
            GenerationFailure failure = (GenerationFailure) generate(request());
            Case c = cases.get(i);
            assertThat(failure.reason()).as(c.type()).isEqualTo(c.reason());
            assertThat(bedrock.calls(MODEL_A) - before).as(c.type() + " attempts").isEqualTo(c.calls());
        }
    }

    @Test
    void whenEveryModelFailsTheCallerGetsAClearFailureWithinTheDeadline() throws Exception {
        bedrock.replies((model, n) -> Reply.error(503, "ServiceUnavailableException", "down"));
        router = router(Map.of(
                "use-cases.answers.deadline", "PT1S",
                "use-cases.answers.retries", "1",
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.fallbacks[0].model", MODEL_B));

        long started = System.nanoTime();
        GenerationFailure failure = (GenerationFailure) generate(request());

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
        assertThat(failure.reason()).isEqualTo(Reason.UNAVAILABLE);
        assertThat(failure.detail()).contains("ServiceUnavailableException");
        assertThat(failure.tryAgainLater()).isTrue();
        assertThat(bedrock.calls(MODEL_A)).isEqualTo(2);
        assertThat(bedrock.calls(MODEL_B)).isEqualTo(2);
    }

    @Test
    void aHangingProviderNeverOutlivesTheDeadline() throws Exception {
        bedrock.replies((model, n) -> Reply.hanging());
        router = router(Map.of(
                "use-cases.answers.deadline", "PT0.5S",
                "use-cases.answers.timeout", "PT30S",
                "use-cases.answers.fallbacks[0].model", MODEL_B));

        long started = System.nanoTime();
        GenerationFailure failure = (GenerationFailure) generate(request());

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(900));
        assertThat(failure.reason()).isEqualTo(Reason.TIMEOUT);
        assertThat(failure.tryAgainLater()).isTrue();
    }

    @Test
    void aShorterRequestDeadlineCutsTheChainOffSoonerButNeverLengthensTheUseCasesDeadline() throws Exception {
        bedrock.replies((model, n) -> Reply.hanging());
        router = router(Map.of(
                "use-cases.answers.deadline", "PT0.6S",
                "use-cases.answers.timeout", "PT30S"));

        long started = System.nanoTime();
        GenerationFailure shorter = (GenerationFailure) generate(
                new GenerationRequest("answers", SYSTEM, List.of(), PROMPT, null, Duration.ofMillis(200)));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(450));
        assertThat(shorter.reason()).isEqualTo(Reason.TIMEOUT);

        started = System.nanoTime();
        GenerationFailure longer = (GenerationFailure) generate(
                new GenerationRequest("answers", SYSTEM, List.of(), PROMPT, null, Duration.ofSeconds(30)));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1000));
        assertThat(longer.reason()).isEqualTo(Reason.TIMEOUT);
        assertThatThrownBy(() -> new GenerationRequest("answers", "", List.of(), PROMPT, null, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theConcurrencyLimitIsEnforcedPerModel() throws Exception {
        bedrock.replies((model, n) -> n == 1 ? Reply.hanging() : Reply.ok("second", 1, 1));
        router = router(Map.of(
                "use-cases.answers.concurrency", "1",
                "use-cases.answers.acquire-wait", "PT0S",
                "use-cases.answers.timeout", "PT5S",
                "use-cases.answers.retries", "0"));

        CompletableFuture<GenerationOutcome> first = router.generate(request());
        waitFor(() -> bedrock.calls(MODEL_A) == 1);
        GenerationOutcome second = router.generate(request()).get(2, TimeUnit.SECONDS);

        assertThat(second).isInstanceOfSatisfying(GenerationFailure.class, failure -> {
            assertThat(failure.reason()).isEqualTo(Reason.RATE_LIMITED);
            assertThat(failure.tryAgainLater()).isTrue();
        });
        assertThat(bedrock.calls(MODEL_A)).isEqualTo(1);
        assertThat(meters.get(ModelMetrics.CALL).tag("outcome", "busy").timer().count()).isEqualTo(1);
        bedrock.release();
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
        assertThat(bedrock.totalCalls()).isZero();
        assertThat(meters.get(ModelMetrics.GENERATION).tag("outcome", "refused_by_guard").timer().count())
                .isEqualTo(1);
    }

    @Test
    void theGuardCanBeWidenedByConfiguration() throws Exception {
        router = router(Map.of("allowed-context-kinds", "HELP,LEDGER"));

        GenerationOutcome outcome = generate(new GenerationRequest("answers", "", List.of(
                new GenerationContextChunk(ModelContextKind.LEDGER, "ledger/9", "balance")), PROMPT, null));

        assertThat(outcome).isInstanceOf(GenerationResult.class);
        assertThat(bedrock.totalCalls()).isEqualTo(1);
    }

    @Test
    void withoutCredentialsEveryModelAbstainsAndNothingIsCalled(CapturedOutput output) throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        credentials = () -> {
            lookups.incrementAndGet();
            throw SdkClientException.create("Unable to load credentials from any of the providers in the chain");
        };
        router = router(Map.of("use-cases.answers.fallbacks[0].model", MODEL_B));

        for (int i = 0; i < 3; i++) {
            GenerationOutcome outcome = generate(request());
            assertThat(outcome).isInstanceOfSatisfying(GenerationFailure.class, failure -> {
                assertThat(failure.reason()).isEqualTo(Reason.DISABLED);
                assertThat(failure.tryAgainLater()).isFalse();
            });
        }
        assertThat(bedrock.totalCalls()).isZero();
        // The empty chain is looked at once, then remembered, and the warning is written once.
        assertThat(lookups.get()).isEqualTo(1);
        assertThat(output.getAll().split("found no credentials", -1)).hasSize(2);
    }

    @Test
    void withRequireCredentialsAMissingChainFailsStartup() {
        credentials = () -> {
            throw SdkClientException.create("none");
        };

        assertThatThrownBy(() -> router(Map.of("require-credentials", "true")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("require-credentials")
                .hasMessageContaining("AWS_ACCESS_KEY_ID");
    }

    @Test
    void aDisabledFallbackDoesNotHideWhyTheFirstModelFailed() throws Exception {
        bedrock.replies((model, n) -> Reply.error(503, "ServiceUnavailableException", "down"));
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
        String echoed = "echo " + PROMPT + " " + SYSTEM + " " + CHUNK;
        bedrock.replies((model, n) -> switch (model) {
            case MODEL_A -> Reply.error(500, "InternalServerException", echoed);
            case MODEL_B -> Reply.error(400, "ValidationException", echoed);
            default -> Reply.ok("PRIVATE-ANSWER-text", 3, 3);
        });
        router = router(Map.of(
                "use-cases.answers.backoff", "PT0.01S",
                "use-cases.answers.fallbacks[0].model", MODEL_B,
                "use-cases.answers.fallbacks[1].model", MODEL_C));
        GenerationRequest request = new GenerationRequest("answers", SYSTEM,
                List.of(new GenerationContextChunk(ModelContextKind.HELP, "help/1", CHUNK)), PROMPT, null);

        GenerationResult result = (GenerationResult) generate(request);

        StringBuilder everything = new StringBuilder(output.getAll()).append(request).append(result);
        for (Meter meter : meters.getMeters()) {
            everything.append(meter.getId());
        }
        assertThat(everything.toString())
                .doesNotContain(PROMPT, SYSTEM, CHUNK, SECRET_KEY, ACCESS_KEY, "PRIVATE-ANSWER-text")
                .contains(MODEL_A, MODEL_C);
    }

    @Test
    void theResidencyGuardRefusesProfilesAndRegionsOutsideIndiaAtStartup() {
        for (String model : List.of("global.anthropic.claude-haiku-5-5", "us.anthropic.claude-haiku-5-5",
                "eu.anthropic.claude-haiku-5-5", "apac.anthropic.claude-haiku-5-5", "jp.openai.gpt-5.6-luna",
                "us-gov.openai.gpt-5.6-luna")) {
            assertThatThrownBy(() -> router(Map.of("use-cases.answers.model", model)))
                    .as(model)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(model)
                    .hasMessageContaining("allow-non-india-inference");
        }
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.region", "us-east-1")))
                .hasMessageContaining("region us-east-1 is outside India");
        // A fallback is checked too.
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.fallbacks[0].model", "global.openai.gpt-5.6-luna")))
                .hasMessageContaining("global cross-Region inference profile");
        assertThat(bedrock.totalCalls()).isZero();
    }

    @Test
    void theResidencyGuardAllowsIndiaProfilesAndPlainModelsInIndiaAndEverythingWhenSwitchedOff() throws Exception {
        for (Map<String, String> settings : List.of(
                Map.of("use-cases.answers.model", "in.openai.gpt-5.6-luna", "use-cases.answers.region", "ap-south-2"),
                Map.of("use-cases.answers.model", "anthropic.claude-haiku-5-5"),
                Map.of("use-cases.answers.model", "global.anthropic.claude-haiku-5-5",
                        "allow-non-india-inference", "true"),
                Map.of("use-cases.answers.region", "us-east-1", "allow-non-india-inference", "true"))) {
            router = router(settings);
            assertThat(generate(request())).as(settings.toString()).isInstanceOf(GenerationResult.class);
            router.close();
            router = null;
        }
    }

    @Test
    void anEndpointOverrideThatIsNotBedrockInIndiaFailsStartupBeforeAnyNetworkCall() {
        String port = bedrock.endpoint().substring(bedrock.endpoint().lastIndexOf(':') + 1);
        List<String> unverified = List.of(
                // The fake itself, and the fake's port over https: no local server outside the test-only path.
                bedrock.endpoint(),
                "https://127.0.0.1:" + port,
                "https://localhost:" + port,
                // Any other https host.
                "https://example.com",
                "https://llm-proxy.internal.example",
                // Look-alikes of the Mumbai endpoint.
                "https://bedrock-runtime.ap-south-1.amazonaws.com.evil.example",
                "https://bedrock-runtime.ap-south-1.amazonaws.com@evil.example",
                "https://user:secret@bedrock-runtime.ap-south-1.amazonaws.com",
                "https://evil.example#@bedrock-runtime.ap-south-1.amazonaws.com",
                "https://evil.example?bedrock-runtime.ap-south-1.amazonaws.com",
                "https://evil.example/bedrock-runtime.ap-south-1.amazonaws.com",
                "https://bedrock-runtime.ap-south-1.amazonaws.com/../evil",
                "https://bedrock-runtime.ap-south-1.amazonaws.com.",
                "https://bedrock-runtime.ap-south-1.amazonaws.com:8443",
                "http://bedrock-runtime.ap-south-1.amazonaws.com",
                "https://evilbedrock-runtime.ap-south-1.amazonaws.com",
                // Bedrock Runtime in another region, or in the other India region than the configured one.
                "https://bedrock-runtime.us-east-1.amazonaws.com",
                "https://bedrock-runtime.ap-south-2.amazonaws.com",
                "https://vpce-0123456789abcdef0.bedrock-runtime.us-east-1.vpce.amazonaws.com",
                // AWS hosts in Mumbai that are not Bedrock Runtime.
                "https://s3.ap-south-1.amazonaws.com",
                "https://bedrock.ap-south-1.amazonaws.com",
                "https://bedrock-runtime-fips.ap-south-1.amazonaws.com",
                "https://evil.bedrock-runtime.ap-south-1.vpce.amazonaws.com",
                "https://vpce-0123456789abcdef0.s3.ap-south-1.vpce.amazonaws.com");
        for (String endpoint : unverified) {
            assertThatThrownBy(() -> productionRouter(Map.of("use-cases.answers.endpoint", endpoint)))
                    .as(endpoint)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("use-cases.answers")
                    .hasMessageContaining("endpoint")
                    .hasMessageNotContaining("secret");
            // A fallback is checked too.
            assertThatThrownBy(() -> productionRouter(Map.of("use-cases.answers.fallbacks[0].endpoint", endpoint)))
                    .as("fallback " + endpoint)
                    .isInstanceOf(IllegalStateException.class);
        }
        // The test-only check accepts the fake and nothing else: a fallback to an unverified host still fails.
        assertThatThrownBy(() -> router(Map.of(
                "use-cases.answers.fallbacks[0].model", MODEL_B,
                "use-cases.answers.fallbacks[0].endpoint", "https://example.com")))
                .hasMessageContaining("not an approved Amazon Bedrock Runtime endpoint");
        assertThat(bedrock.totalCalls()).isZero();
        assertThat(bedrock.received()).isEmpty();
    }

    @Test
    void theRegionalAndVpcBedrockEndpointsInIndiaAreAccepted() {
        for (List<String> accepted : List.of(
                List.of("ap-south-1", "https://bedrock-runtime.ap-south-1.amazonaws.com"),
                List.of("ap-south-1", "https://bedrock-runtime.ap-south-1.amazonaws.com/"),
                List.of("ap-south-1", "https://bedrock-runtime.ap-south-1.amazonaws.com:443"),
                List.of("ap-south-1", "https://Bedrock-Runtime.AP-South-1.amazonaws.com"),
                List.of("ap-south-2", "https://bedrock-runtime.ap-south-2.amazonaws.com"),
                List.of("ap-south-1", "https://vpce-029dea71225152fde.bedrock-runtime.ap-south-1.vpce.amazonaws.com"),
                List.of("ap-south-1",
                        "https://vpce-029dea71225152fde-1a2b3c4d.bedrock-runtime.ap-south-1.vpce.amazonaws.com"),
                List.of("ap-south-2", "https://vpce-029dea71225152fde-1a2b3c4d-ap-south-2a"
                        + ".bedrock-runtime.ap-south-2.vpce.amazonaws.com"))) {
            ModelTarget resolved = ModelTarget.resolve("answers", target(accepted.get(0), accepted.get(1)), false);
            assertThat(resolved.endpoint()).as(accepted.toString()).hasToString(accepted.get(1));
        }
        // The application builds with one; building makes no call.
        router = productionRouter(Map.of(
                "use-cases.answers.endpoint", "https://bedrock-runtime.ap-south-1.amazonaws.com",
                "use-cases.answers.fallbacks[0].region", "ap-south-2",
                "use-cases.answers.fallbacks[0].endpoint", "https://bedrock-runtime.ap-south-2.amazonaws.com"));
        assertThat(router).isNotNull();
    }

    @Test
    void inIndiaOnlyModeABlankEndpointIsPinnedSoSdkLevelEndpointSettingsCannotRedirectIt(@TempDir Path dir)
            throws Exception {
        String fake = bedrock.endpoint();
        Path config = dir.resolve("config");
        Path credentialsFile = Files.writeString(dir.resolve("credentials"), "");
        // Every SDK-level endpoint setting at once, pointing at the fake, plus a profile region and FIPS and
        // dual-stack switches that could change or break the host.
        Files.writeString(config, """
                [default]
                region = us-east-1
                endpoint_url = %1$s
                use_fips_endpoint = true
                use_dualstack_endpoint = true
                services = redirect
                bedrock_runtime =
                  endpoint_url = %1$s
                [services redirect]
                bedrock_runtime =
                  endpoint_url = %1$s
                """.formatted(fake));
        Map<String, String> sdkSettings = new LinkedHashMap<>();
        sdkSettings.put("aws.configFile", config.toString());
        sdkSettings.put("aws.sharedCredentialsFile", credentialsFile.toString());
        sdkSettings.put("aws.profile", "default");
        sdkSettings.put("aws.endpointUrlBedrockRuntime", fake);
        sdkSettings.put("aws.endpointUrl", fake);
        sdkSettings.put("aws.region", "us-east-1");
        sdkSettings.put("aws.useFipsEndpoint", "true");
        sdkSettings.put("aws.useDualstackEndpoint", "true");
        Map<String, String> saved = new HashMap<>();
        sdkSettings.forEach((name, value) -> saved.put(name, System.setProperty(name, value)));
        try {
            ModelTarget pinned = ModelTarget.resolve("answers", target("ap-south-1", ""), false);
            assertThat(pinned.endpoint()).hasToString("https://bedrock-runtime.ap-south-1.amazonaws.com");
            assertThat(ModelTarget.resolve("answers", target("ap-south-2", " "), false).endpoint())
                    .hasToString("https://bedrock-runtime.ap-south-2.amazonaws.com");

            assertThat(sentTo(pinned, false))
                    .isEqualTo(URI.create("https://bedrock-runtime.ap-south-1.amazonaws.com/model/"
                            + pinned.model() + "/converse"));

            // With allow-non-india-inference: true and no override, the SDK resolves the endpoint itself, so
            // the same settings (less FIPS and dual-stack, which the SDK refuses with any custom endpoint) do
            // take effect: the check above is not vacuous.
            System.clearProperty("aws.useFipsEndpoint");
            System.clearProperty("aws.useDualstackEndpoint");
            Files.writeString(config, "[default]\nendpoint_url = " + fake + "\n");
            ModelTarget unpinned = ModelTarget.resolve("answers", target("ap-south-1", ""), true);
            assertThat(unpinned.endpoint()).isNull();
            assertThat(sentTo(unpinned, true).getAuthority()).isEqualTo(URI.create(fake).getAuthority());
        } finally {
            saved.forEach((name, value) -> {
                if (value == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, value);
                }
            });
        }
        assertThat(bedrock.totalCalls()).isZero();
        assertThat(bedrock.received()).isEmpty();
    }

    /**
     * The URL an SDK client built the application's way would send a Converse request to. An interceptor reads
     * the signed request just before transmission and aborts it, and the HTTP client is a stub that counts calls,
     * so nothing reaches the network.
     */
    private URI sentTo(ModelTarget target, boolean allowNonIndiaInference) {
        AtomicReference<SdkHttpRequest> seen = new AtomicReference<>();
        AtomicInteger transmitted = new AtomicInteger();
        class Aborted extends RuntimeException {
            Aborted() {
                super("aborted before transmission", null, false, false);
            }
        }
        ExecutionInterceptor capture = new ExecutionInterceptor() {
            @Override
            public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
                seen.set(context.httpRequest());
                throw new Aborted();
            }
        };
        SdkAsyncHttpClient http = new SdkAsyncHttpClient() {
            @Override
            public CompletableFuture<Void> execute(AsyncExecuteRequest request) {
                transmitted.incrementAndGet();
                return CompletableFuture.failedFuture(new IllegalStateException("no network in this test"));
            }

            @Override
            public void close() {
            }
        };
        try (BedrockRuntimeAsyncClient sdk = ModelConfiguration.bedrock(target, allowNonIndiaInference, credentials,
                http, List.of(capture))) {
            CompletableFuture<?> call = sdk.converse(ConverseRequest.builder()
                    .modelId(target.model())
                    .messages(Message.builder().role(ConversationRole.USER).content(ContentBlock.fromText(PROMPT))
                            .build())
                    .build());
            assertThatThrownBy(() -> call.get(5, TimeUnit.SECONDS)).hasRootCauseInstanceOf(Aborted.class);
        }
        assertThat(transmitted).hasValue(0);
        return seen.get().getUri();
    }

    @Test
    void withNonIndiaInferenceAllowedAnyHttpsHostIsAcceptedButNeverPlainHttpOrALocalServer() {
        for (List<String> accepted : List.of(
                List.of("ap-south-1", "https://example.com"),
                List.of("ap-south-1", "https://llm-proxy.internal.example:8443"),
                List.of("us-east-1", "https://bedrock-runtime.us-east-1.amazonaws.com"),
                List.of("ap-south-1", "https://bedrock-runtime.ap-south-1.amazonaws.com"))) {
            ModelTarget resolved = ModelTarget.resolve("answers", target(accepted.get(0), accepted.get(1)), true);
            assertThat(resolved.endpoint()).as(accepted.toString()).hasToString(accepted.get(1));
        }
        assertThatThrownBy(() -> ModelTarget.resolve("answers",
                target("ap-south-1", "https://bedrock-runtime.us-east-1.amazonaws.com"), true))
                .hasMessageContaining("not in region ap-south-1");
        for (String endpoint : List.of(bedrock.endpoint(), "http://localhost:8080", "http://example.com",
                "https://user@example.com", "https://example.com/path", "https://example.com?q")) {
            assertThatThrownBy(() -> ModelTarget.resolve("answers", target("ap-south-1", endpoint), true))
                    .as(endpoint)
                    .hasMessageContaining("https URL with a host only");
        }
        assertThat(bedrock.totalCalls()).isZero();
    }

    @Test
    void settingsThatCouldNeverWorkFailStartup() {
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.endpoint", "http://example.com")))
                .hasMessageContaining("https");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.endpoint",
                "https://bedrock-runtime.us-east-1.amazonaws.com")))
                .hasMessageContaining("not an approved Amazon Bedrock Runtime endpoint for region ap-south-1");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.provider", "gemini")))
                .hasMessageContaining("provider");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.model", "../admin")))
                .hasMessageContaining("model");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.region", "mumbai")))
                .hasMessageContaining("region");
        assertThatThrownBy(() -> router(Map.of("use-cases.answers.temperature", "3")))
                .hasMessageContaining("temperature");
    }

    @Test
    void localBackoffDoublesUpToItsCapAndARetryAfterIsAMinimumTheCapDoesNotShorten() {
        ModelTarget target = ModelTarget.resolve("answers", ModelProperties.Target.DEFAULTS, false);

        assertThat(ModelRouter.backoff(target, 0, Duration.ZERO)).isEqualTo(Duration.ofMillis(200));
        assertThat(ModelRouter.backoff(target, 2, Duration.ZERO)).isEqualTo(Duration.ofMillis(800));
        assertThat(ModelRouter.backoff(target, 9, Duration.ZERO)).isEqualTo(Duration.ofSeconds(2));
        // A shorter Retry-After does not cut the local backoff short.
        assertThat(ModelRouter.backoff(target, 2, Duration.ofMillis(300))).isEqualTo(Duration.ofMillis(800));
        assertThat(ModelRouter.backoff(target, 0, Duration.ofSeconds(1))).isEqualTo(Duration.ofSeconds(1));
        // backoff-max (2 s here) caps only the local backoff, never the provider's delay.
        assertThat(ModelRouter.backoff(target, 0, Duration.ofSeconds(60))).isEqualTo(Duration.ofSeconds(60));
        assertThat(ModelRouter.backoff(target, 9, Duration.ofSeconds(30))).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void theAdapterReadsTheProvidersRetryHintFromTheErrorResponse() {
        Instant now = Instant.parse("2026-12-25T10:00:00Z");

        assertThat(BedrockModelClient.retryAfter(response(Map.of()), now)).isZero();
        assertThat(BedrockModelClient.retryAfter(null, now)).isZero();
        assertThat(BedrockModelClient.retryAfter(response(Map.of("Retry-After", "3")), now))
                .isEqualTo(Duration.ofSeconds(3));
        assertThat(BedrockModelClient.retryAfter(response(Map.of("retry-after", " 7 ")), now))
                .isEqualTo(Duration.ofSeconds(7));
        assertThat(BedrockModelClient.retryAfter(response(Map.of("Retry-After", "Fri, 25 Dec 2026 10:00:30 GMT")),
                now)).isEqualTo(Duration.ofSeconds(30));
        assertThat(BedrockModelClient.retryAfter(response(Map.of("Retry-After", "Fri, 25 Dec 2026 09:59:00 GMT")),
                now)).isZero();
        assertThat(BedrockModelClient.retryAfter(response(Map.of("x-amz-retry-after", "1500")), now))
                .isEqualTo(Duration.ofMillis(1500));
        assertThat(BedrockModelClient.retryAfter(response(Map.of("Retry-After", "2", "x-amz-retry-after", "4500")),
                now)).isEqualTo(Duration.ofMillis(4500));
        assertThat(BedrockModelClient.retryAfter(response(Map.of("Retry-After", "soon", "x-amz-retry-after", "-1")),
                now)).isZero();
        assertThat(BedrockModelClient.retryAfter(response(Map.of("Retry-After", "99999999999999999999")), now))
                .isEqualTo(Duration.ofHours(1));
    }

    private static SdkHttpResponse response(Map<String, String> headers) {
        SdkHttpResponse.Builder builder = SdkHttpResponse.builder().statusCode(429);
        headers.forEach(builder::putHeader);
        return builder.build();
    }

    private GenerationRequest request() {
        return new GenerationRequest("answers", SYSTEM, List.of(), PROMPT, null);
    }

    private GenerationOutcome generate(GenerationRequest request) throws Exception {
        return router.generate(request).get(5, TimeUnit.SECONDS);
    }

    /** A router on the local fake, through the test-only endpoint check. */
    private ModelRouter router(Map<String, String> overrides) {
        Map<String, String> settings = new HashMap<>(Map.of("use-cases.answers.endpoint", bedrock.endpoint()));
        settings.putAll(overrides);
        return ModelConfiguration.router(properties(settings), credentials, meters, bedrock.endpointCheck());
    }

    /** A router built the way the application builds it, with no endpoint override unless one is given. */
    private ModelRouter productionRouter(Map<String, String> overrides) {
        return ModelConfiguration.router(properties(overrides), credentials, meters);
    }

    private static ModelProperties properties(Map<String, String> overrides) {
        Map<String, String> settings = new HashMap<>(Map.of(
                "use-cases.answers.model", MODEL_A,
                "use-cases.answers.deadline", "PT3S",
                "use-cases.answers.backoff", "PT0.01S"));
        settings.putAll(overrides);
        Map<String, String> prefixed = new HashMap<>();
        settings.forEach((name, value) -> prefixed.put("societix.copilot.models." + name, value));
        return new Binder(new MapConfigurationPropertySource(prefixed))
                .bind("societix.copilot.models", Bindable.of(ModelProperties.class))
                .orElseThrow(() -> new IllegalStateException("not bound"));
    }

    private static ModelProperties.Target target(String region, String endpoint) {
        return new ModelProperties.Target(null, null, region, endpoint, null, null, null, null, null, null, null,
                null).orElse(ModelProperties.Target.DEFAULTS);
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
