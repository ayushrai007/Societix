package com.societix.treasury.domain;

import com.societix.platform.error.ProblemCode;

/** A vendor-bill failure with its catalogue code (docs/api/conventions.md section 5). */
public class VendorBillException extends RuntimeException {

    private static final String SUFFIX = "VENDOR-BILL";

    private final ProblemCode problem;
    private final String suffix;
    private final String title;

    private VendorBillException(ProblemCode problem, String suffix, String title, String detail) {
        super(detail);
        this.problem = problem;
        this.suffix = suffix;
        this.title = title;
    }

    public static VendorBillException invalid(String detail) {
        return new VendorBillException(ProblemCode.VALIDATION, SUFFIX, "Invalid vendor bill", detail);
    }

    public static VendorBillException notFound() {
        return new VendorBillException(ProblemCode.NOT_FOUND, SUFFIX, "Vendor bill not found", "Vendor bill was not found");
    }

    public static VendorBillException vendorNotFound() {
        return new VendorBillException(ProblemCode.NOT_FOUND, "VENDOR", "Vendor not found", "Vendor was not found");
    }

    public static VendorBillException staleVersion(long current) {
        return new VendorBillException(ProblemCode.STALE_VERSION, null, "Stale version",
                "The vendor bill has changed; its current version is " + current);
    }

    public static VendorBillException idempotencyConflict() {
        return new VendorBillException(ProblemCode.IDEMPOTENCY_CONFLICT, null, "Idempotency conflict",
                "The idempotency key is already used for another vendor bill");
    }

    public static VendorBillException makerChecker() {
        return new VendorBillException(ProblemCode.MAKER_CHECKER, null, "Maker-checker conflict",
                "A vendor bill must be approved by a different user than the one who recorded it");
    }

    public static VendorBillException invalidTransition(String detail) {
        return new VendorBillException(ProblemCode.INVALID_TRANSITION, SUFFIX, "Vendor bill conflict", detail);
    }

    public static VendorBillException duplicateInvoice() {
        return new VendorBillException(ProblemCode.CONFLICT, null, "Duplicate vendor invoice",
                "This vendor invoice number is already recorded for the vendor");
    }

    public static VendorBillException periodClosed(String detail) {
        return new VendorBillException(ProblemCode.CONFLICT, null, "Accounting period closed", detail);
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
