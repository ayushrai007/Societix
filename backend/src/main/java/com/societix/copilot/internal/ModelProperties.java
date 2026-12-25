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
 * <p>API keys are never properties: a target names the environment variable that holds its key.
 */
@ConfigurationProperties("societix.copilot.models")
record ModelProperties(
        @DefaultValue("HELP") Set<ModelContextKind> allowedContextKinds,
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
            String endpoint,
            String apiVersion,
            String path,
            String region,
            String project,
            String apiKeyVariable,
            Duration timeout,
            Integer retries,
            Duration backoff,
            Duration backoffMax,
            Integer maxOutputTokens,
            String thinkingLevel,
            Integer concurrency,
            Duration acquireWait,
            List<Target> fallbacks) {

        UseCase {
            fallbacks = fallbacks == null ? List.of() : List.copyOf(fallbacks);
        }

        /** The first model, then each fallback in order, every unset field filled in. */
        List<Target> chain() {
            Target primary = new Target(provider, model, endpoint, apiVersion, path, region, project,
                    apiKeyVariable, timeout, retries, backoff, backoffMax, maxOutputTokens, thinkingLevel,
                    concurrency, acquireWait).orElse(Target.DEFAULTS);
            List<Target> chain = new ArrayList<>();
            chain.add(primary);
            fallbacks.forEach(fallback -> chain.add(fallback.orElse(primary)));
            return chain;
        }
    }

    /** One model to call. {@code null} fields are inherited. */
    record Target(
            String provider,
            String model,
            String endpoint,
            String apiVersion,
            String path,
            String region,
            String project,
            String apiKeyVariable,
            Duration timeout,
            Integer retries,
            Duration backoff,
            Duration backoffMax,
            Integer maxOutputTokens,
            String thinkingLevel,
            Integer concurrency,
            Duration acquireWait) {

        /** Gemini 3.5 Flash-Lite on the Gemini API: the product owner's choice (SOC-181). */
        static final Target DEFAULTS = new Target(
                "gemini",
                "gemini-3.5-flash-lite",
                "https://generativelanguage.googleapis.com",
                "v1beta",
                "/{version}/models/{model}:generateContent",
                "",
                "",
                "SOCIETIX_COPILOT_GEMINI_API_KEY",
                Duration.ofSeconds(5),
                1,
                Duration.ofMillis(200),
                Duration.ofSeconds(2),
                1024,
                "minimal",
                16,
                Duration.ofMillis(250));

        Target orElse(Target parent) {
            return new Target(
                    pick(provider, parent.provider),
                    pick(model, parent.model),
                    pick(endpoint, parent.endpoint),
                    pick(apiVersion, parent.apiVersion),
                    pick(path, parent.path),
                    pick(region, parent.region),
                    pick(project, parent.project),
                    pick(apiKeyVariable, parent.apiKeyVariable),
                    pick(timeout, parent.timeout),
                    pick(retries, parent.retries),
                    pick(backoff, parent.backoff),
                    pick(backoffMax, parent.backoffMax),
                    pick(maxOutputTokens, parent.maxOutputTokens),
                    pick(thinkingLevel, parent.thinkingLevel),
                    pick(concurrency, parent.concurrency),
                    pick(acquireWait, parent.acquireWait));
        }

        private static <T> T pick(T value, T parent) {
            return value != null ? value : parent;
        }
    }
}
