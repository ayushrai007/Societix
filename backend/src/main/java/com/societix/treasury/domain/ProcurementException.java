package com.societix.treasury.domain;

import com.societix.platform.error.ProblemCode;

/** A procurement failure with its catalogue code (docs/api/conventions.md section 5). */
public class ProcurementException extends RuntimeException {

    private static final String SUFFIX = "PURCHASE-REQUEST";

    private final ProblemCode problem;
    private final String suffix;
    private final String title;

    private ProcurementException(ProblemCode problem, String suffix, String title, String detail) {
        super(detail);
        this.problem = problem;
        this.suffix = suffix;
        this.title = title;
    }

    public static ProcurementException invalid(String detail) {
        return new ProcurementException(ProblemCode.VALIDATION, SUFFIX, "Invalid purchase request", detail);
    }

    public static ProcurementException notFound() {
        return new ProcurementException(ProblemCode.NOT_FOUND, SUFFIX, "Purchase request not found",
                "Purchase request was not found");
    }

    public static ProcurementException quotationNotFound() {
        return new ProcurementException(ProblemCode.NOT_FOUND, "QUOTATION", "Quotation not found",
                "Quotation was not found");
    }

    public static ProcurementException vendorNotFound() {
        return new ProcurementException(ProblemCode.NOT_FOUND, "VENDOR", "Vendor not found", "Vendor was not found");
    }

    public static ProcurementException revisionNotFound() {
        return new ProcurementException(ProblemCode.NOT_FOUND, SUFFIX, "Revision not found",
                "The purchase request has no such submitted revision");
    }

    public static ProcurementException documentNotFound() {
        return new ProcurementException(ProblemCode.NOT_FOUND, "QUOTATION", "Document not found",
                "The quotation has no document");
    }

    public static ProcurementException staleVersion(String what, long current) {
        return new ProcurementException(ProblemCode.STALE_VERSION, null, "Stale version",
                "The " + what + " has changed; its current version is " + current);
    }

    public static ProcurementException invalidTransition(String detail) {
        return new ProcurementException(ProblemCode.INVALID_TRANSITION, SUFFIX, "Purchase request conflict", detail);
    }

    public static ProcurementException duplicateVendor() {
        return new ProcurementException(ProblemCode.CONFLICT, null, "Duplicate quotation",
                "This vendor already has a quotation for the purchase request");
    }

    // ---- purchase orders and goods receipts (part 2) ---------------------------------------------------

    public static ProcurementException invalidOrder(String detail) {
        return new ProcurementException(ProblemCode.VALIDATION, "PURCHASE-ORDER", "Invalid purchase order", detail);
    }

    public static ProcurementException orderNotFound() {
        return new ProcurementException(ProblemCode.NOT_FOUND, "PURCHASE-ORDER", "Purchase order not found",
                "Purchase order was not found");
    }

    public static ProcurementException orderRevisionNotFound() {
        return new ProcurementException(ProblemCode.NOT_FOUND, "PURCHASE-ORDER", "Revision not found",
                "The purchase order has no such submitted revision");
    }

    public static ProcurementException orderTransition(String detail) {
        return new ProcurementException(ProblemCode.INVALID_TRANSITION, "PURCHASE-ORDER", "Purchase order conflict",
                detail);
    }

    public static ProcurementException invalidReceipt(String detail) {
        return new ProcurementException(ProblemCode.VALIDATION, "GOODS-RECEIPT", "Invalid goods receipt", detail);
    }

    public static ProcurementException receiptNotFound() {
        return new ProcurementException(ProblemCode.NOT_FOUND, "GOODS-RECEIPT", "Goods receipt not found",
                "Goods receipt was not found");
    }

    public static ProcurementException receiptTransition(String detail) {
        return new ProcurementException(ProblemCode.INVALID_TRANSITION, "GOODS-RECEIPT", "Goods receipt conflict",
                detail);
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
