package com.societix.platform.files.internal;

/** An upload request that cannot be carried out, with the problem code it is reported under. */
final class FileProblem extends RuntimeException {

    private final int status;
    private final String code;
    private final String title;

    private FileProblem(int status, String code, String title, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
        this.title = title;
    }

    static FileProblem invalid(String detail) {
        return new FileProblem(400, "SOC-400-VALIDATION", "Validation failed", detail);
    }

    static FileProblem notFound() {
        return new FileProblem(404, "SOC-404-NOT-FOUND", "Not found", "File was not found");
    }

    static FileProblem conflict(String detail) {
        return new FileProblem(409, "SOC-409-CONFLICT", "Conflict", detail);
    }

    static FileProblem idempotencyConflict() {
        return new FileProblem(409, "SOC-409-IDEMPOTENCY-CONFLICT", "Conflict",
                "The Idempotency-Key was already used with a different request");
    }

    int status() {
        return status;
    }

    String code() {
        return code;
    }

    String title() {
        return title;
    }
}
