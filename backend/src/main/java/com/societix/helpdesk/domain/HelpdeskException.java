package com.societix.helpdesk.domain;

/** A helpdesk request that cannot be carried out, with the HTTP status class it maps to. */
public class HelpdeskException extends RuntimeException {

    public enum Kind {
        INVALID,
        FORBIDDEN,
        NOT_FOUND,
        CONFLICT
    }

    private final Kind kind;

    private HelpdeskException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public static HelpdeskException invalid(String message) {
        return new HelpdeskException(Kind.INVALID, message);
    }

    public static HelpdeskException forbidden(String message) {
        return new HelpdeskException(Kind.FORBIDDEN, message);
    }

    public static HelpdeskException notFound(String message) {
        return new HelpdeskException(Kind.NOT_FOUND, message);
    }

    public static HelpdeskException conflict(String message) {
        return new HelpdeskException(Kind.CONFLICT, message);
    }

    public Kind kind() {
        return kind;
    }
}
