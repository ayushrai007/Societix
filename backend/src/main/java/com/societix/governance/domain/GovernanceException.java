package com.societix.governance.domain;

/** A governance request that cannot be carried out, with the HTTP status class it maps to. */
public class GovernanceException extends RuntimeException {

    public enum Kind {
        INVALID,
        FORBIDDEN,
        NOT_FOUND,
        CONFLICT
    }

    private final Kind kind;

    private GovernanceException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public static GovernanceException invalid(String message) {
        return new GovernanceException(Kind.INVALID, message);
    }

    public static GovernanceException forbidden(String message) {
        return new GovernanceException(Kind.FORBIDDEN, message);
    }

    public static GovernanceException notFound(String message) {
        return new GovernanceException(Kind.NOT_FOUND, message);
    }

    public static GovernanceException conflict(String message) {
        return new GovernanceException(Kind.CONFLICT, message);
    }

    public Kind kind() {
        return kind;
    }
}
