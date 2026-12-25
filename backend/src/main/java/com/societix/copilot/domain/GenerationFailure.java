package com.societix.copilot.domain;

import java.util.Objects;

/**
 * A generation that produced no text. {@code detail} is a fixed, operator-facing sentence; it never holds
 * prompt or response text.
 */
public record GenerationFailure(Reason reason, String detail) implements GenerationOutcome {

    public GenerationFailure {
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(detail, "detail");
    }

    /** Whether the caller should say "try again later" (true) or abstain with a handoff (false). */
    public boolean tryAgainLater() {
        return reason.transientFailure;
    }

    public enum Reason {
        /** No model answered before its timeout or before the use case's deadline. */
        TIMEOUT(true),
        /** The provider throttled the request or its quota is spent, or the local concurrency limit was full. */
        RATE_LIMITED(true),
        /** The provider failed (5xx, network error, access denied, or a model unknown in the region). */
        UNAVAILABLE(true),
        /** The data-residency guard refused the request before any network call. */
        REFUSED_BY_GUARD(false),
        /** The provider answered but the answer was empty, blocked or unreadable, or the request was refused. */
        BAD_RESPONSE(false),
        /** No model is configured for the use case (provider {@code none}, or no AWS credentials found). */
        DISABLED(false);

        private final boolean transientFailure;

        Reason(boolean transientFailure) {
            this.transientFailure = transientFailure;
        }
    }
}
