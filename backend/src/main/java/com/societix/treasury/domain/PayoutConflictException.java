package com.societix.treasury.domain;

/** A payout command that conflicts with the payout's state, the maker-checker rule or a reused key. */
public class PayoutConflictException extends RuntimeException {

    /** Which catalogue code the conflict answers with (docs/api/conventions.md section 5). */
    public enum Kind {
        INVALID_TRANSITION,
        MAKER_CHECKER,
        IDEMPOTENCY_CONFLICT,
        STALE_VERSION
    }

    private final Kind kind;

    public PayoutConflictException(String message) {
        this(Kind.INVALID_TRANSITION, message);
    }

    public PayoutConflictException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
