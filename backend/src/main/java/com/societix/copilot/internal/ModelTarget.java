package com.societix.copilot.internal;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A validated model to call for one use case: where, how long, how often, and how many at once.
 *
 * @param endpoint the endpoint to call: the validated override, or, while {@code allow-non-india-inference} is
 *     {@code false} and no override is set, the Regional Bedrock Runtime endpoint of {@code region} in India,
 *     pinned so that no SDK-level endpoint setting can change it; {@code null} only while
 *     {@code allow-non-india-inference} is {@code true} (or for a target that can never be called), leaving the
 *     SDK to resolve it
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
     * request to be processed outside India, or to an endpoint that is not Bedrock in India, while
     * {@code allowNonIndiaInference} is off.
     */
    static ModelTarget resolve(String useCase, ModelProperties.Target target, boolean allowNonIndiaInference) {
        return resolve(useCase, target, allowNonIndiaInference, ModelTarget::checkEndpoint);
    }

    /** {@link #resolve(String, ModelProperties.Target, boolean)} with another endpoint check, for tests. */
    static ModelTarget resolve(String useCase, ModelProperties.Target target, boolean allowNonIndiaInference,
                               EndpointCheck endpoints) {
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
        URI endpoint = endpoints.check(where, trim(target.endpoint()), region, allowNonIndiaInference);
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

    /**
     * The application's check of an endpoint override; returns the URI to call. An override must be an https
     * URL with a host only (no user info, path, query or fragment). While {@code allowNonIndiaInference} is off,
     * the host must also be an Amazon Bedrock Runtime endpoint for {@code region} in India:
     * {@code bedrock-runtime.<region>.amazonaws.com}, or an interface VPC endpoint
     * {@code vpce-<id>[-<suffix>][-<zone>].bedrock-runtime.<region>.vpce.amazonaws.com}, on port 443.
     *
     * <p>With no override, while {@code allowNonIndiaInference} is off, this returns the Regional endpoint
     * {@link #regionalEndpoint} of an India {@code region}, which the client then sets as its endpoint override:
     * the AWS SDK would otherwise resolve the endpoint itself, and it reads {@code AWS_ENDPOINT_URL},
     * {@code AWS_ENDPOINT_URL_BEDROCK_RUNTIME}, the {@code aws.endpointUrl} and
     * {@code aws.endpointUrlBedrockRuntime} system properties and {@code endpoint_url} in the shared config file,
     * none of which this check sees. It returns {@code null} (the SDK resolves the endpoint) only while
     * {@code allowNonIndiaInference} is on, or for a region outside India, which {@link #resolve} then refuses
     * for a Bedrock target.
     *
     * <p>There is no setting that accepts plain http or a local server: tests reach their fake through
     * {@link EndpointCheck}.
     */
    static URI checkEndpoint(String where, String value, String region, boolean allowNonIndiaInference) {
        if (value.isEmpty()) {
            return !allowNonIndiaInference && INDIA_REGIONS.contains(region) ? regionalEndpoint(region) : null;
        }
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException exception) {
            throw new IllegalStateException(where + "endpoint is not a URL");
        }
        String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
        boolean bare = host != null
                && "https".equalsIgnoreCase(uri.getScheme())
                && uri.getRawUserInfo() == null
                && (uri.getRawPath() == null || uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
        if (!bare) {
            throw new IllegalStateException(where + "endpoint must be an https URL with a host only "
                    + "(no user info, path, query or fragment)");
        }
        if (!allowNonIndiaInference) {
            // The authority must be exactly the host, or the host and port 443: nothing the URI parser might
            // read differently from the HTTP client.
            String authority = uri.getRawAuthority().toLowerCase(Locale.ROOT);
            boolean onlyHost = authority.equals(host) || authority.equals(host + ":443");
            if (!onlyHost || !approvedIndiaEndpoint(host, region)) {
                throw new IllegalStateException(where + "endpoint " + host + " is not an approved Amazon Bedrock "
                        + "Runtime endpoint for region " + region + " in India. While "
                        + "allow-non-india-inference is false, an override must be https://bedrock-runtime."
                        + region + ".amazonaws.com or a Bedrock Runtime VPC endpoint (https://vpce-<id>"
                        + ".bedrock-runtime." + region + ".vpce.amazonaws.com) on port 443, with region one of "
                        + String.join(", ", INDIA_REGIONS.stream().sorted().toList())
                        + ". Leave it empty to use the AWS endpoint of the region");
            }
            return uri;
        }
        if (host.endsWith(".amazonaws.com") && !host.contains("." + region + ".")) {
            throw new IllegalStateException(where + "endpoint " + host + " is not in region " + region);
        }
        return uri;
    }

    /** The Regional Amazon Bedrock Runtime endpoint AWS lists for {@code region}. */
    static URI regionalEndpoint(String region) {
        return URI.create("https://bedrock-runtime." + region + ".amazonaws.com");
    }

    /**
     * Whether {@code host} is an Amazon Bedrock Runtime endpoint for {@code region}, and that region is in
     * India: the Regional endpoint AWS lists for the region, or an interface VPC endpoint's DNS name for it.
     * Bedrock Runtime has no FIPS or dual-stack endpoint in either India Region.
     */
    static boolean approvedIndiaEndpoint(String host, String region) {
        if (!INDIA_REGIONS.contains(region)) {
            return false;
        }
        if (host.equals(regionalEndpoint(region).getHost())) {
            return true;
        }
        return Pattern.matches("vpce-[0-9a-f]{8,17}(-[a-z0-9]{8})?(-" + Pattern.quote(region) + "[a-z])?"
                + Pattern.quote(".bedrock-runtime." + region + ".vpce.amazonaws.com"), host);
    }

    /**
     * Checks an endpoint override and returns the URI to call. The application always uses
     * {@link ModelTarget#checkEndpoint}; only tests pass another, which accepts their local fake server.
     */
    @FunctionalInterface
    interface EndpointCheck {
        URI check(String where, String value, String region, boolean allowNonIndiaInference);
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
