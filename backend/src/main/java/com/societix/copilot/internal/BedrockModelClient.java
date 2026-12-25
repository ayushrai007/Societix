package com.societix.copilot.internal;

import com.societix.copilot.domain.GenerationContextChunk;
import com.societix.copilot.domain.GenerationFailure.Reason;
import com.societix.copilot.domain.GenerationRequest;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.AccessDeniedException;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.InferenceConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.InternalServerException;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.ModelErrorException;
import software.amazon.awssdk.services.bedrockruntime.model.ModelNotReadyException;
import software.amazon.awssdk.services.bedrockruntime.model.ModelTimeoutException;
import software.amazon.awssdk.services.bedrockruntime.model.ResourceNotFoundException;
import software.amazon.awssdk.services.bedrockruntime.model.ServiceQuotaExceededException;
import software.amazon.awssdk.services.bedrockruntime.model.ServiceUnavailableException;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ThrottlingException;
import software.amazon.awssdk.services.bedrockruntime.model.TokenUsage;
import software.amazon.awssdk.services.bedrockruntime.model.ValidationException;

/**
 * Amazon Bedrock's Converse API through the AWS SDK for Java v2 async client. This is the only class that
 * sees the SDK's request and response types; the rest of the copilot sees {@link ModelClient}.
 *
 * <p>The SDK's own retries are off (the router retries), and each call carries the attempt timeout it is
 * given. Credentials come only from the provider chain behind {@link AwsCredentials}; when it has none, the
 * model abstains with no network call. Nothing here logs, and no failure detail carries request or response
 * text or a provider's error message, which can echo the prompt.
 *
 * <p>A retryable failure carries the provider's retry hint, read from the error response's headers:
 * {@code Retry-After} (delta-seconds or an HTTP-date) and {@code x-amz-retry-after} (milliseconds, as the AWS
 * SDK itself reads it). The longer one wins; with neither, the hint is zero. The router treats it as the
 * least pause before the next attempt on the same model.
 */
final class BedrockModelClient implements ModelClient {

    /** How long past the SDK's own timeout the adapter waits before it gives up on the future itself. */
    private static final Duration GRACE = Duration.ofMillis(250);

    /** Retry hints are capped here only to keep the arithmetic safe; any hint this long misses every deadline. */
    private static final Duration MAX_RETRY_AFTER = Duration.ofHours(1);

    private final BedrockRuntimeAsyncClient bedrock;
    private final AwsCredentials credentials;

    BedrockModelClient(BedrockRuntimeAsyncClient bedrock, AwsCredentials credentials) {
        this.bedrock = bedrock;
        this.credentials = credentials;
    }

    @Override
    public ModelCall call(ModelTarget target, GenerationRequest request, int maxOutputTokens, Duration timeout) {
        if (!credentials.available()) {
            return failed(Reason.DISABLED, false,
                    "No AWS credentials were found by the default provider chain, so this model abstains");
        }
        CompletableFuture<ConverseResponse> future = bedrock.converse(converse(target, request, maxOutputTokens,
                timeout));
        try {
            return parse(future.get(timeout.plus(GRACE).toNanos(), TimeUnit.NANOSECONDS));
        } catch (TimeoutException exception) {
            future.cancel(true);
            return failed(Reason.TIMEOUT, true, "Bedrock did not answer before the attempt timeout");
        } catch (InterruptedException exception) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return failed(Reason.TIMEOUT, false, "Bedrock call stopped at the use case deadline");
        } catch (CancellationException exception) {
            return failed(Reason.TIMEOUT, false, "Bedrock call was cancelled");
        } catch (ExecutionException exception) {
            return failure(exception.getCause());
        }
    }

    private static ConverseRequest converse(ModelTarget target, GenerationRequest request, int maxOutputTokens,
                                            Duration timeout) {
        List<ContentBlock> content = new ArrayList<>();
        for (GenerationContextChunk chunk : request.contextChunks()) {
            content.add(ContentBlock.fromText("Source " + chunk.kind() + " " + chunk.sourceId() + ":\n"
                    + chunk.text()));
        }
        content.add(ContentBlock.fromText(request.userText()));
        InferenceConfiguration.Builder inference = InferenceConfiguration.builder().maxTokens(maxOutputTokens);
        if (target.temperature() != null) {
            inference.temperature(target.temperature());
        }
        ConverseRequest.Builder converse = ConverseRequest.builder()
                .modelId(target.model())
                .messages(Message.builder().role(ConversationRole.USER).content(content).build())
                .inferenceConfig(inference.build())
                .overrideConfiguration(AwsRequestOverrideConfiguration.builder()
                        .apiCallTimeout(timeout)
                        .apiCallAttemptTimeout(timeout)
                        .build());
        if (!request.systemPrompt().isBlank()) {
            converse.system(SystemContentBlock.fromText(request.systemPrompt()));
        }
        return converse.build();
    }

    private static ModelCall parse(ConverseResponse response) {
        StopReason stop = response.stopReason();
        if (stop == StopReason.GUARDRAIL_INTERVENED || stop == StopReason.CONTENT_FILTERED) {
            return failed(Reason.BAD_RESPONSE, false, "Bedrock blocked the answer (" + stop + ")");
        }
        StringBuilder text = new StringBuilder();
        if (response.output() != null && response.output().message() != null) {
            for (ContentBlock block : response.output().message().content()) {
                // Reasoning blocks and anything else that is not plain answer text are dropped.
                if (block.text() != null) {
                    text.append(block.text());
                }
            }
        }
        if (text.isEmpty()) {
            return failed(Reason.BAD_RESPONSE, false, "Bedrock answered with no text");
        }
        TokenUsage usage = response.usage();
        int tokensIn = usage == null || usage.inputTokens() == null ? 0 : usage.inputTokens();
        int tokensOut = usage == null || usage.outputTokens() == null ? 0 : usage.outputTokens();
        return new ModelCall.Answered(text.toString(), tokensIn, tokensOut);
    }

    /** Maps an SDK failure to a typed one. The exception's message is never used: it can echo the prompt. */
    static ModelCall.Failed failure(Throwable error) {
        Throwable cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        ModelCall.Failed failed = classify(cause);
        if (failed.retryable() && cause instanceof AwsServiceException service
                && service.awsErrorDetails() != null) {
            Duration hint = retryAfter(service.awsErrorDetails().sdkHttpResponse(), Instant.now());
            if (hint.isPositive()) {
                return new ModelCall.Failed(failed.reason(), true, hint, failed.detail());
            }
        }
        return failed;
    }

    /**
     * The pause the provider asked for in an error response: the longer of {@code Retry-After} (seconds or an
     * HTTP-date, relative to {@code now}) and {@code x-amz-retry-after} (milliseconds). Zero when neither is
     * present or readable, or a date is already past.
     */
    static Duration retryAfter(SdkHttpResponse response, Instant now) {
        if (response == null) {
            return Duration.ZERO;
        }
        Duration standard = header(response, "Retry-After").map(value -> retryAfterValue(value, now))
                .orElse(Duration.ZERO);
        Duration amazon = header(response, "x-amz-retry-after").map(BedrockModelClient::millis)
                .orElse(Duration.ZERO);
        Duration longer = standard.compareTo(amazon) >= 0 ? standard : amazon;
        return longer.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : longer;
    }

    private static Optional<String> header(SdkHttpResponse response, String name) {
        return response.firstMatchingHeader(name).map(String::trim).filter(value -> !value.isEmpty());
    }

    private static Duration retryAfterValue(String value, Instant now) {
        if (value.chars().allMatch(Character::isDigit)) {
            return value.length() > 7 ? MAX_RETRY_AFTER : Duration.ofSeconds(Long.parseLong(value));
        }
        try {
            Duration until = Duration.between(now,
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
            return until.isNegative() ? Duration.ZERO : until;
        } catch (DateTimeException exception) {
            return Duration.ZERO;
        }
    }

    private static Duration millis(String value) {
        if (!value.chars().allMatch(Character::isDigit)) {
            return Duration.ZERO;
        }
        return value.length() > 10 ? MAX_RETRY_AFTER : Duration.ofMillis(Long.parseLong(value));
    }

    private static ModelCall.Failed classify(Throwable cause) {
        return switch (cause) {
            case ThrottlingException ignored ->
                    failed(Reason.RATE_LIMITED, true, "Bedrock throttled the request (ThrottlingException)");
            case ModelNotReadyException ignored ->
                    failed(Reason.UNAVAILABLE, true, "Bedrock model is not ready (ModelNotReadyException)");
            case ServiceQuotaExceededException ignored ->
                    failed(Reason.RATE_LIMITED, false, "Bedrock quota exceeded (ServiceQuotaExceededException)");
            case ModelTimeoutException ignored ->
                    failed(Reason.TIMEOUT, true, "Bedrock model timed out (ModelTimeoutException)");
            case ServiceUnavailableException ignored ->
                    failed(Reason.UNAVAILABLE, true, "Bedrock is unavailable (ServiceUnavailableException)");
            case InternalServerException ignored ->
                    failed(Reason.UNAVAILABLE, true, "Bedrock failed (InternalServerException)");
            case ValidationException ignored ->
                    failed(Reason.BAD_RESPONSE, false, "Bedrock refused the request (ValidationException)");
            case AccessDeniedException ignored -> failed(Reason.UNAVAILABLE, false,
                    "Bedrock denied access (AccessDeniedException): check the IAM policy and model access");
            case ResourceNotFoundException ignored -> failed(Reason.UNAVAILABLE, false,
                    "Bedrock does not know this model in this region (ResourceNotFoundException)");
            case ModelErrorException ignored ->
                    failed(Reason.UNAVAILABLE, false, "Bedrock model failed (ModelErrorException)");
            case AwsServiceException service -> byStatus(service.statusCode());
            case ApiCallTimeoutException ignored ->
                    failed(Reason.TIMEOUT, true, "Bedrock did not answer before the attempt timeout");
            case ApiCallAttemptTimeoutException ignored ->
                    failed(Reason.TIMEOUT, true, "Bedrock did not answer before the attempt timeout");
            case null, default -> failed(Reason.UNAVAILABLE, true, "Bedrock could not be reached");
        };
    }

    private static ModelCall.Failed byStatus(int status) {
        if (status == 429) {
            return failed(Reason.RATE_LIMITED, true, "Bedrock answered 429");
        }
        if (status == 408) {
            return failed(Reason.TIMEOUT, true, "Bedrock answered 408");
        }
        if (status >= 500) {
            return failed(Reason.UNAVAILABLE, true, "Bedrock answered " + status);
        }
        if (status == 400) {
            return failed(Reason.BAD_RESPONSE, false, "Bedrock refused the request (400)");
        }
        // 401, 403 (signature, credentials), 404 and the rest: retrying cannot help, a fallback might.
        return failed(Reason.UNAVAILABLE, false, "Bedrock answered " + status
                + " (check credentials, IAM policy, region and model)");
    }

    private static ModelCall.Failed failed(Reason reason, boolean retryable, String detail) {
        return new ModelCall.Failed(reason, retryable, Duration.ZERO, detail);
    }
}
