package com.societix.treasury.domain;

/**
 * A vendor-master failure with its HTTP status and catalogue code (docs/api/conventions.md section 5).
 */
public class VendorException extends RuntimeException {

    private final int status;
    private final String title;
    private final String code;

    private VendorException(int status, String title, String code, String detail) {
        super(detail);
        this.status = status;
        this.title = title;
        this.code = code;
    }

    public static VendorException invalid(String detail) {
        return new VendorException(400, "Invalid vendor request", "SOC-400-VALIDATION-VENDOR", detail);
    }

    public static VendorException vendorNotFound() {
        return new VendorException(404, "Vendor not found", "SOC-404-NOT-FOUND-VENDOR", "Vendor was not found");
    }

    public static VendorException revisionNotFound() {
        return new VendorException(
                404, "Bank revision not found", "SOC-404-NOT-FOUND-VENDOR", "Bank revision was not found");
    }

    public static VendorException staleVersion(long current) {
        return new VendorException(
                409,
                "Stale version",
                "SOC-409-STALE-VERSION",
                "The vendor has changed; its current version is " + current);
    }

    public static VendorException idempotencyConflict() {
        return new VendorException(
                409,
                "Idempotency conflict",
                "SOC-409-IDEMPOTENCY-CONFLICT",
                "The idempotency key is already used for another request");
    }

    public static VendorException makerChecker() {
        return new VendorException(
                409,
                "Maker-checker conflict",
                "SOC-409-MAKER-CHECKER",
                "A bank account must be approved by a different user than the one who proposed it");
    }

    public static VendorException invalidTransition(String detail) {
        return new VendorException(409, "Vendor conflict", "SOC-409-INVALID-TRANSITION-VENDOR", detail);
    }

    public static VendorException conflict(String detail) {
        return new VendorException(409, "Vendor conflict", "SOC-409-CONFLICT", detail);
    }

    public static VendorException unavailable() {
        return new VendorException(
                503,
                "Service unavailable",
                "SOC-503-SERVICE-UNAVAILABLE",
                "Vendor data encryption is not configured");
    }

    public int status() {
        return status;
    }

    public String title() {
        return title;
    }

    public String code() {
        return code;
    }
}
