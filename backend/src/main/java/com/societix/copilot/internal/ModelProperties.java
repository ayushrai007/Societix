package com.societix.copilot.internal;

import com.societix.copilot.domain.ModelContextKind;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code societix.copilot.models.*}: which model serves each copilot use case, with its limits and its
 * ordered fallbacks. Every field of a use case or a fallback may be left out; a use case falls back to
 * {@link Target#DEFAULTS} and a fallback to its use case. The reference is {@code docs/api/copilot-models.md}.
 *
 * <p>AWS credentials are never properties: the Bedrock adapter reads them only from the AWS default
 * credentials provider chain (environment variables, or an IAM role or instance profile).
 *
 * @param allowNonIndiaInference whether a model id or region that may process outside India is accepted;
 *     {@code false} (the default) fails startup on one
 * @param requireCredentials whether startup fails when the default chain finds no AWS credentials;
 *     {@code false} (the default) lets the application start and every Bedrock model abstain
 */
@ConfigurationProperties("societix.copilot.models")
record ModelProperties(
        @DefaultValue("HELP") Set<ModelContextKind> allowedContextKinds,
        @DefaultValue("false") boolean allowNonIndiaInference,
        @DefaultValue("false") boolean requireCredentials,
        @DefaultValue("64") int maxInFlight,
        @DefaultValue("PT2S") Duration connectTimeout,
        Map<String, UseCase> useCases) {

    ModelProperties {
        allowedContextKinds = allowedContextKinds == null ? Set.of() : Set.copyOf(allowedContextKinds);
        useCases = useCases == null ? Map.of() : Map.copyOf(useCases);
        if (maxInFlight < 1) {
            throw new IllegalStateException("societix.copilot.models.max-in-flight must be positive");
        }
        if (connectTimeout == null || connectTimeout.isNegative() || connectTimeout.isZero()) {
            throw new IllegalStateException("societix.copilot.models.connect-timeout must be positive");
        }
    }

    /** One use case: its deadline, its first model (the fields below) and its ordered fallbacks. */
    record UseCase(
            @DefaultValue("PT10S") Duration deadline,
            String provider,
            String model,
            String region,
            String endpoint,
            Duration timeout,
            Integer retries,
            Duration backoff,
            Duration backoffMax,
            Integer maxOutputTokens,
            String temperature,
            Integer concurrency,
            Duration acquireWait,
            List<Target> fallbacks) {

        UseCase {
            fallbacks = fallbacks == null ? List.of() : List.copyOf(fallbacks);
        }

        /** The first model, then each fallback in order, every unset field filled in. */
        List<Target> chain() {
            Target primary = new Target(provider, model, region, endpoint, timeout, retries, backoff, backoffMax,
                    maxOutputTokens, temperature, concurrency, acquireWait).orElse(Target.DEFAULTS);
            List<Target> chain = new ArrayList<>();
            chain.add(primary);
            fallbacks.forEach(fallback -> chain.add(fallback.orElse(primary)));
            return chain;
        }
    }

    /**
     * One model to call. {@code null} fields are inherited. An empty {@code endpoint} means the Regional
     * Bedrock Runtime endpoint of the region, pinned while {@code allow-non-india-inference} is {@code false}
     * (see {@link ModelTarget#checkEndpoint}); an empty {@code temperature} means none is sent, so the model's
     * default applies.
     */
    record Target(
            String provider,
            String model,
            String region,
            String endpoint,
            Duration timeout,
            Integer retries,
            Duration backoff,
            Duration backoffMax,
            Integer maxOutputTokens,
            String temperature,
            Integer concurrency,
            Duration acquireWait) {

        /**
         * Claude Haiku 5.5 on Amazon Bedrock through the India inference profile, called from Mumbai. This
         * default is pending the product owner's choice between it and OpenAI GPT-5.6 Luna (SOC-181).
         */
        static final Target DEFAULTS = new Target(
                "bedrock",
                "in.anthropic.claude-haiku-5-5",
                "ap-south-1",
                "",
                Duration.ofSeconds(5),
                1,
                Duration.ofMillis(200),
                Duration.ofSeconds(2),
                1024,
                "",
                16,
                Duration.ofMillis(250));

        Target orElse(Target parent) {
            return new Target(
                    pick(provider, parent.provider),
                    pick(model, parent.model),
                    pick(region, parent.region),
                    pick(endpoint, parent.endpoint),
                    pick(timeout, parent.timeout),
                    pick(retries, parent.retries),
                    pick(backoff, parent.backoff),
                    pick(backoffMax, parent.backoffMax),
                    pick(maxOutputTokens, parent.maxOutputTokens),
                    pick(temperature, parent.temperature),
                    pick(concurrency, parent.concurrency),
                    pick(acquireWait, parent.acquireWait));
        }

        private static <T> T pick(T value, T parent) {
            return value != null ? value : parent;
        }
    }
}
