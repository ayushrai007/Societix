package com.societix.copilot.domain;

import java.util.concurrent.CompletableFuture;

/**
 * The copilot's one port to a language model (dd-04 section 8). Callers never see a vendor SDK, a model
 * name or an HTTP client; the model behind each use case is chosen by configuration
 * ({@code societix.copilot.models.*}, see {@code docs/api/copilot-models.md}).
 */
public interface TextGenerator {

    /**
     * Generates text for one request off the caller's thread.
     *
     * <p>The returned future always completes normally, and no later than the use case's deadline: with a
     * {@link GenerationResult}, or with a {@link GenerationFailure} that says whether to try again later or
     * to abstain. It never hangs and never completes exceptionally.
     *
     * @throws IllegalArgumentException when the request names a use case that is not configured
     */
    CompletableFuture<GenerationOutcome> generate(GenerationRequest request);
}
