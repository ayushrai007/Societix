package com.societix.copilot.internal;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** A validated model to call for one use case: where, how long, how often, and how many at once. */
record ModelTarget(
        String useCase,
        String provider,
        String model,
        URI generateUri,
        String region,
        String apiKeyVariable,
        Duration timeout,
        int retries,
        Duration backoff,
        Duration backoffMax,
        int maxOutputTokens,
        String thinkingLevel,
        int concurrency,
        Duration acquireWait) {

    static final String GEMINI = "gemini";
    static final String NONE = "none";

    private static final Set<String> PROVIDERS = Set.of(GEMINI, NONE);
    private static final Set<String> THINKING_LEVELS = Set.of("", "minimal", "low", "medium", "high");
    private static final Pattern SAFE_SEGMENT = Pattern.compile("[A-Za-z0-9._-]*");
    private static final Pattern VARIABLE = Pattern.compile("[A-Z][A-Z0-9_]*");

    /** Checks one filled-in target and fails startup on a setting that could never work. */
    static ModelTarget resolve(String useCase, ModelProperties.Target target) {
        String where = "societix.copilot.models.use-cases." + useCase + " (" + target.model() + "): ";
        String provider = target.provider().trim().toLowerCase(Locale.ROOT);
        if (!PROVIDERS.contains(provider)) {
            throw new IllegalStateException(where + "provider must be one of " + PROVIDERS);
        }
        String model = segment(where, "model", target.model());
        if (model.isEmpty()) {
            throw new IllegalStateException(where + "model is required");
        }
        String region = segment(where, "region", target.region());
        String version = segment(where, "api-version", target.apiVersion());
        String project = segment(where, "project", target.project());
        String thinking = target.thinkingLevel().trim().toLowerCase(Locale.ROOT);
        if (!THINKING_LEVELS.contains(thinking)) {
            throw new IllegalStateException(where + "thinking-level must be one of " + THINKING_LEVELS);
        }
        if (!VARIABLE.matcher(target.apiKeyVariable()).matches()) {
            throw new IllegalStateException(where + "api-key-variable must be an environment variable name");
        }
        positive(where, "timeout", target.timeout());
        positive(where, "backoff", target.backoff());
        positive(where, "backoff-max", target.backoffMax());
        if (target.acquireWait().isNegative()) {
            throw new IllegalStateException(where + "acquire-wait must not be negative");
        }
        if (target.retries() < 0 || target.retries() > 5) {
            throw new IllegalStateException(where + "retries must be between 0 and 5");
        }
        if (target.concurrency() < 1) {
            throw new IllegalStateException(where + "concurrency must be positive");
        }
        if (target.maxOutputTokens() < 1) {
            throw new IllegalStateException(where + "max-output-tokens must be positive");
        }
        URI uri = provider.equals(NONE) ? URI.create("none:" + model)
                : generateUri(where, target.endpoint() + target.path(), version, model, region, project);
        return new ModelTarget(useCase, provider, model, uri, region, target.apiKeyVariable(), target.timeout(),
                target.retries(), target.backoff(), target.backoffMax(), target.maxOutputTokens(), thinking,
                target.concurrency(), target.acquireWait());
    }

    /** The provider and model this target names; the concurrency limit is shared per pair. */
    String permitKey() {
        return provider + "/" + model;
    }

    private static URI generateUri(
            String where, String template, String version, String model, String region, String project) {
        for (String[] placeholder : new String[][] {
                {"{version}", version}, {"{model}", model}, {"{region}", region}, {"{project}", project}}) {
            if (template.contains(placeholder[0]) && placeholder[1].isEmpty()) {
                throw new IllegalStateException(where + "endpoint or path uses " + placeholder[0]
                        + " but it is not set");
            }
            template = template.replace(placeholder[0], placeholder[1]);
        }
        URI uri;
        try {
            uri = URI.create(template);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(where + "endpoint and path do not form a URL");
        }
        boolean loopback = "http".equals(uri.getScheme())
                && ("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
        if (uri.getHost() == null || !("https".equals(uri.getScheme()) || loopback) || uri.getQuery() != null) {
            throw new IllegalStateException(where + "endpoint must be an https URL with no query");
        }
        return uri;
    }

    private static String segment(String where, String name, String value) {
        String trimmed = value == null ? "" : value.trim();
        if (!SAFE_SEGMENT.matcher(trimmed).matches()) {
            throw new IllegalStateException(where + name + " may hold only letters, digits, '.', '_' and '-'");
        }
        return trimmed;
    }

    private static void positive(String where, String name, Duration value) {
        if (value.isNegative() || value.isZero()) {
            throw new IllegalStateException(where + name + " must be positive");
        }
    }
}
