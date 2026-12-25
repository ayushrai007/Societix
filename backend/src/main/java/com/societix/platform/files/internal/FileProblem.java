package com.societix.platform.files.internal;

import com.societix.platform.error.ProblemCode;

/** An upload request that cannot be carried out, with the problem code it is reported under. */
final class FileProblem extends RuntimeException {

    private final ProblemCode code;

    private FileProblem(ProblemCode code, String detail) {
        super(detail);
        this.code = code;
    }

    static FileProblem invalid(String detail) {
        return new FileProblem(ProblemCode.VALIDATION, detail);
    }

    static FileProblem notFound() {
        return new FileProblem(ProblemCode.NOT_FOUND, "File was not found");
    }

    static FileProblem conflict(String detail) {
        return new FileProblem(ProblemCode.CONFLICT, detail);
    }

    static FileProblem idempotencyConflict() {
        return new FileProblem(ProblemCode.IDEMPOTENCY_CONFLICT,
                "The Idempotency-Key was already used with a different request");
    }

    ProblemCode code() {
        return code;
    }
}
