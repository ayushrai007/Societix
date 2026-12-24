package com.societix.platform.error;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * The one catalogue of problem codes (docs/api/conventions.md section 5). A code has the form
 * {@code SOC-<status>-<SLUG>}; a module may add a suffix after the shared slug, such as
 * {@code SOC-404-NOT-FOUND-PAYOUT}. Clients match on the shared slug.
 */
public enum ProblemCode {
    VALIDATION(400, "VALIDATION", "Validation failed"),
    UNAUTHENTICATED(401, "UNAUTHENTICATED", "Unauthenticated"),
    FORBIDDEN(403, "FORBIDDEN", "Forbidden"),
    NOT_FOUND(404, "NOT-FOUND", "Not found"),
    METHOD_NOT_ALLOWED(405, "METHOD-NOT-ALLOWED", "Method not allowed"),
    NOT_ACCEPTABLE(406, "NOT-ACCEPTABLE", "Not acceptable"),
    STALE_VERSION(409, "STALE-VERSION", "Stale version"),
    INVALID_TRANSITION(409, "INVALID-TRANSITION", "Invalid transition"),
    IDEMPOTENCY_CONFLICT(409, "IDEMPOTENCY-CONFLICT", "Idempotency conflict"),
    MAKER_CHECKER(409, "MAKER-CHECKER", "Maker-checker conflict"),
    CONFLICT(409, "CONFLICT", "Conflict"),
    PAYLOAD_TOO_LARGE(413, "PAYLOAD-TOO-LARGE", "Payload too large"),
    UNSUPPORTED_MEDIA_TYPE(415, "UNSUPPORTED-MEDIA-TYPE", "Unsupported media type"),
    RATE_LIMITED(429, "RATE-LIMITED", "Too many requests"),
    INTERNAL(500, "INTERNAL", "Internal error"),
    SERVICE_UNAVAILABLE(503, "SERVICE-UNAVAILABLE", "Service unavailable");

    private final int status;
    private final String slug;
    private final String title;

    ProblemCode(int status, String slug, String title) {
        this.status = status;
        this.slug = slug;
        this.title = title;
    }

    public int status() {
        return status;
    }

    public String title() {
        return title;
    }

    /** The shared code, for example {@code SOC-409-STALE-VERSION}. */
    public String code() {
        return "SOC-" + status + "-" + slug;
    }

    /** The shared code with a module suffix, for example {@code SOC-404-NOT-FOUND-PAYOUT}. */
    public String code(String suffix) {
        return suffix == null || suffix.isBlank() ? code() : code() + "-" + suffix.toUpperCase(Locale.ROOT);
    }

    /** The documentation URI for this shared code; module suffixes share it. */
    public String type() {
        return "https://errors.societix.dev/" + slug.toLowerCase(Locale.ROOT);
    }

    /** The shared code for an HTTP status that has no more specific code. */
    public static ProblemCode forStatus(int status) {
        return switch (status) {
            case 409 -> CONFLICT;
            default -> Arrays.stream(values())
                    .filter(code -> code.status == status)
                    .findFirst()
                    .orElse(status >= 500 ? INTERNAL : VALIDATION);
        };
    }

    /** The catalogue entry whose code is a prefix of {@code code}, if any. */
    public static Optional<ProblemCode> of(String code) {
        return Arrays.stream(values())
                .filter(entry -> code.equals(entry.code()) || code.startsWith(entry.code() + "-"))
                .reduce((first, second) -> second.code().length() > first.code().length() ? second : first);
    }
}
