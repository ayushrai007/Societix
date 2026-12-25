package com.societix.governance.domain;

import com.societix.platform.error.ProblemCode;

/** A poll failure with its catalogue code (docs/api/conventions.md section 5). */
public class PollException extends RuntimeException {

    private static final String SUFFIX = "POLL";

    private final ProblemCode problem;
    private final String suffix;
    private final String title;

    private PollException(ProblemCode problem, String suffix, String title, String detail) {
        super(detail);
        this.problem = problem;
        this.suffix = suffix;
        this.title = title;
    }

    public static PollException invalid(String detail) {
        return new PollException(ProblemCode.VALIDATION, SUFFIX, "Invalid poll request", detail);
    }

    public static PollException forbidden(String detail) {
        return new PollException(ProblemCode.FORBIDDEN, null, null, detail);
    }

    public static PollException notFound() {
        return new PollException(ProblemCode.NOT_FOUND, SUFFIX, "Poll not found", "Poll was not found");
    }

    public static PollException responseNotFound() {
        return new PollException(ProblemCode.NOT_FOUND, SUFFIX, "Response not found", "No response has been recorded yet");
    }

    public static PollException staleVersion(long current) {
        return new PollException(ProblemCode.STALE_VERSION, null, "Stale version",
                "The poll has changed; its current version is " + current);
    }

    public static PollException idempotencyConflict() {
        return new PollException(ProblemCode.IDEMPOTENCY_CONFLICT, null, "Idempotency conflict",
                "The idempotency key is already used for another poll");
    }

    public static PollException invalidTransition(String detail) {
        return new PollException(ProblemCode.INVALID_TRANSITION, SUFFIX, "Poll conflict", detail);
    }

    public static PollException alreadyResponded() {
        return new PollException(ProblemCode.CONFLICT, null, "Already responded",
                "This member or unit has already responded to the poll");
    }

    public ProblemCode problem() {
        return problem;
    }

    public String suffix() {
        return suffix;
    }

    public String title() {
        return title;
    }
}
