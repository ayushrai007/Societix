package com.societix.copilot.domain;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * One request to a model.
 *
 * @param useCase configured use case, such as {@code answers} or {@code drafts}; it picks the models
 * @param systemPrompt instructions for the model; may be empty
 * @param contextChunks grounding passages; their kinds are checked by the data-residency guard
 * @param userText the user's text
 * @param maxOutputTokens a lower output cap for this request, or {@code null} for the use case's cap; it can
 *     never raise the configured cap
 * @param deadline a shorter deadline for this request, or {@code null} for the use case's deadline; it can
 *     never lengthen the configured deadline
 */
public record GenerationRequest(
        String useCase,
        String systemPrompt,
        List<GenerationContextChunk> contextChunks,
        String userText,
        Integer maxOutputTokens,
        Duration deadline) {

    public GenerationRequest {
        if (useCase == null || useCase.isBlank()) {
            throw new IllegalArgumentException("useCase is required");
        }
        Objects.requireNonNull(systemPrompt, "systemPrompt");
        contextChunks = List.copyOf(Objects.requireNonNull(contextChunks, "contextChunks"));
        if (userText == null || userText.isBlank()) {
            throw new IllegalArgumentException("userText is required");
        }
        if (maxOutputTokens != null && maxOutputTokens < 1) {
            throw new IllegalArgumentException("maxOutputTokens must be positive");
        }
        if (deadline != null && (deadline.isNegative() || deadline.isZero())) {
            throw new IllegalArgumentException("deadline must be positive");
        }
    }

    /** A request that runs under the use case's own deadline. */
    public GenerationRequest(String useCase, String systemPrompt, List<GenerationContextChunk> contextChunks,
                             String userText, Integer maxOutputTokens) {
        this(useCase, systemPrompt, contextChunks, userText, maxOutputTokens, null);
    }

    /** Leaves every piece of prompt text out, so a logged request never carries user or tenant data. */
    @Override
    public String toString() {
        return "GenerationRequest[useCase=" + useCase + ", contextChunks=" + contextChunks.size()
                + ", maxOutputTokens=" + maxOutputTokens + ", deadline=" + deadline + "]";
    }
}
