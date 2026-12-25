package com.societix.copilot.internal;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A validated model to call for one use case: where, how long, how often, and how many at once.
 *
 * @param endpoint an endpoint override, or {@code null} for the AWS endpoint of {@code region}
 * @param temperature the sampling temperature to send, or {@code null} to send none
 */
record ModelTarget(
        String useCase,
        String provider,
        String model,
        String region,
        URI endpoint,
        Duration timeout,
        int retries,
        Duration backoff,
        Duration backoffMax,
        int maxOutputTokens,
        Float temperature,
        int concurrency,
        Duration acquireWait) {

    static final String BEDROCK = "bedrock";
    static final String NONE = "none";

    /** AWS Regions in India: Asia Pacific (Mumbai) and Asia Pacific (Hyderabad). */
    static final Set<String> INDIA_REGIONS = Set.of("ap-south-1", "ap-south-2");

    private static final Set<String> PROVIDERS = Set.of(BEDROCK, NONE);
    /** A Bedrock model id or inference profile id; ARNs (with {@code /}) are not accepted. */
    private static final Pattern MODEL_ID = Pattern.compile("[A-Za-z0-9._:-]{1,200}");
    private static final Pattern REGION = Pattern.compile("[a-z]{2}(-[a-z]+)+-[0-9]");
    /**
     * The first segment of a cross-Region inference profile id: {@code global}, {@code apac}, or a
     * two-letter geography such as {@code us}, {@code eu}, {@code jp} or {@code in}, optionally {@code -gov}.
     */
    private static final Pattern PROFILE_PREFIX = Pattern.compile("global|apac|[a-z]{2}(-gov)?");

    /**
     * Checks one filled-in target and fails startup on a setting that could never work, or that could send a
     * request to be processed outside India while {@code allowNonIndiaInference} is off.
     */
    static ModelTarget resolve(String useCase, ModelProperties.Target target, boolean allowNonIndiaInference) {
        String where = "societix.copilot.models.use-cases." + useCase + " (" + target.model() + "): ";
        String provider = trim(target.provider()).toLowerCase(Locale.ROOT);
        if (!PROVIDERS.contains(provider)) {
            throw new IllegalStateException(where + "provider must be one of " + PROVIDERS);
        }
        String model = trim(target.model());
        if (!MODEL_ID.matcher(model).matches()) {
            throw new IllegalStateException(where + "model must be a Bedrock model or inference profile id "
                    + "(letters, digits, '.', '_', ':' and '-')");
        }
        String region = trim(target.region());
        if (!REGION.matcher(region).matches()) {
            throw new IllegalStateException(where + "region must be an AWS Region such as ap-south-1");
        }
        URI endpoint = endpoint(where, trim(target.endpoint()), region);
        Float temperature = temperature(where, trim(target.temperature()));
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
        if (provider.equals(BEDROCK) && !allowNonIndiaInference) {
            String outside = outsideIndia(model, region);
            if (outside != null) {
                throw new IllegalStateException(where + outside + ". Use an in. inference profile (for example "
                        + "in.anthropic.claude-haiku-5-5) from ap-south-1 or ap-south-2, or set "
                        + "societix.copilot.models.allow-non-india-inference: true to accept processing "
                        + "outside India");
            }
        }
        return new ModelTarget(useCase, provider, model, region, endpoint, target.timeout(), target.retries(),
                target.backoff(), target.backoffMax(), target.maxOutputTokens(), temperature, target.concurrency(),
                target.acquireWait());
    }

    /**
     * Why this model id and region could process a request outside India, or {@code null} when they cannot:
     * an {@code in.} profile, or a plain model id, called in Mumbai or Hyderabad.
     */
    static String outsideIndia(String model, String region) {
        if (!INDIA_REGIONS.contains(region)) {
            return "region " + region + " is outside India (" + String.join(", ", INDIA_REGIONS.stream().sorted()
                    .toList()) + ")";
        }
        String[] segments = model.split("\\.");
        String first = segments[0].toLowerCase(Locale.ROOT);
        if (first.equals("in")) {
            return null;
        }
        if (first.equals("global")) {
            return "model " + model + " is a global cross-Region inference profile, which may process the "
                    + "request in any commercial AWS Region";
        }
        if (PROFILE_PREFIX.matcher(first).matches() || segments.length >= 3) {
            return "model " + model + " is a cross-Region inference profile for a geography outside India";
        }
        return null;
    }

    /** The provider, region and model this target names; the concurrency limit is shared per triple. */
    String permitKey() {
        return provider + "/" + region + "/" + model;
    }

    private static URI endpoint(String where, String value, String region) {
        if (value.isEmpty()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(where + "endpoint is not a URL");
        }
        boolean loopback = "http".equals(uri.getScheme())
                && ("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
        boolean bare = (uri.getPath() == null || uri.getPath().isEmpty() || uri.getPath().equals("/"))
                && uri.getQuery() == null && uri.getUserInfo() == null;
        if (uri.getHost() == null || !("https".equals(uri.getScheme()) || loopback) || !bare) {
            throw new IllegalStateException(where + "endpoint must be an https URL with no path or query");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.endsWith(".amazonaws.com") && !host.contains("." + region + ".")) {
            throw new IllegalStateException(where + "endpoint " + host + " is not in region " + region);
        }
        return uri;
    }

    private static Float temperature(String where, String value) {
        if (value.isEmpty()) {
            return null;
        }
        float parsed;
        try {
            parsed = Float.parseFloat(value);
        } catch (NumberFormatException exception) {
            throw new IllegalStateException(where + "temperature must be a number from 0 to 1, or empty");
        }
        if (!(parsed >= 0 && parsed <= 1)) {
            throw new IllegalStateException(where + "temperature must be a number from 0 to 1, or empty");
        }
        return parsed;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static void positive(String where, String name, Duration value) {
        if (value.isNegative() || value.isZero()) {
            throw new IllegalStateException(where + name + " must be positive");
        }
    }
}
