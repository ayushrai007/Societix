package com.societix.copilot.internal;

import com.societix.copilot.domain.GenerationFailure;
import com.societix.copilot.domain.GenerationRequest;
import java.time.Duration;

/**
 * One provider adapter. It makes a single attempt, bounded by {@code timeout}; retries, fallbacks,
 * deadlines, limits and metrics belong to {@link ModelRouter}. An adapter never logs prompt or response
 * text, and never throws.
 */
interface ModelClient {

    ModelCall call(ModelTarget target, GenerationRequest request, int maxOutputTokens, Duration timeout);

    /** The result of one attempt. */
    sealed interface ModelCall {

        record Answered(String text, int tokensIn, int tokensOut) implements ModelCall {
            @Override
            public String toString() {
                return "Answered[tokensIn=" + tokensIn + ", tokensOut=" + tokensOut + "]";
            }
        }

        /**
         * @param retryable whether the same model may be tried again (timeouts, throttling and 5xx only)
         * @param retryAfter a pause the provider asked for, or {@link Duration#ZERO}
         */
        record Failed(GenerationFailure.Reason reason, boolean retryable, Duration retryAfter, String detail)
                implements ModelCall {}
    }
}
