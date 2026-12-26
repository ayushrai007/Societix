package com.societix.copilot.domain;

import java.time.Duration;
import java.util.Objects;

/**
 * Generated text with what it cost. {@code tokensOut} includes thinking tokens, which are billed as output.
 * {@code latency} is measured from the {@link TextGenerator#generate} call, so it includes retries and
 * fallbacks.
 */
public record GenerationResult(
        String text, int tokensIn, int tokensOut, Duration latency, String provider, String model)
        implements GenerationOutcome {

    public GenerationResult {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(latency, "latency");
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(model, "model");
    }

    /** Leaves the generated text out, so a logged result never carries model output. */
    @Override
    public String toString() {
        return "GenerationResult[provider=" + provider + ", model=" + model + ", tokensIn=" + tokensIn
                + ", tokensOut=" + tokensOut + ", latency=" + latency + ", text=<" + text.length() + " chars>]";
    }
}
