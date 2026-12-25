package com.societix.treasury.domain;

import com.societix.platform.error.ProblemCode;

/**
 * A vendor-master failure with its HTTP status and catalogue code (docs/api/conventions.md section 5).
 */
public class VendorException extends RuntimeException {

    private final ProblemCode problem;
    private final String suffix;
    private final String title;

    private VendorException(ProblemCode problem, String suffix, String title, String detail) {
        super(detail);
        this.problem = problem;
        this.suffix = suffix;
        this.title = title;
    }

    public static VendorException invalid(String detail) {
        return new VendorException(ProblemCode.VALIDATION, "VENDOR", "Invalid vendor request", detail);
    }

    public static VendorException vendorNotFound() {
        return new VendorException(ProblemCode.NOT_FOUND, "VENDOR", "Vendor not found", "Vendor was not found");
    }

    public static VendorException revisionNotFound() {
        return new VendorException(
                ProblemCode.NOT_FOUND, "VENDOR", "Bank revision not found", "Bank revision was not found");
    }

    public static VendorException staleVersion(long current) {
        return staleVersion("vendor", current);
    }

    public static VendorException staleVersion(String what, long current) {
        return new VendorException(
                ProblemCode.STALE_VERSION,
                null,
                "Stale version",
                "The " + what + " has changed; its current version is " + current);
    }

    public static VendorException idempotencyConflict() {
        return new VendorException(
                ProblemCode.IDEMPOTENCY_CONFLICT,
                null,
                "Idempotency conflict",
                "The idempotency key is already used for another request");
    }

    public static VendorException makerChecker() {
        return new VendorException(
                ProblemCode.MAKER_CHECKER,
                null,
                "Maker-checker conflict",
                "A bank account must be approved by a different user than the one who proposed it");
    }

    public static VendorException invalidTransition(String detail) {
        return new VendorException(ProblemCode.INVALID_TRANSITION, "VENDOR", "Vendor conflict", detail);
    }

    public static VendorException conflict(String detail) {
        return new VendorException(ProblemCode.CONFLICT, null, "Vendor conflict", detail);
    }

    public static VendorException unavailable() {
        return new VendorException(
                ProblemCode.SERVICE_UNAVAILABLE,
                null,
                "Service unavailable",
                "Vendor data encryption is not configured");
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
