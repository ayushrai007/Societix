package com.societix.platform;

/**
 * Public platform error used when a module rejects malformed request values. It always answers
 * {@code 400 SOC-400-VALIDATION}, with an optional module suffix such as {@code FINANCIAL-STATEMENT}.
 */
public final class BadRequestException extends RuntimeException {

    private final String title;
    private final String suffix;

    public BadRequestException(String title, String detail, String suffix) {
        super(detail);
        this.title = title;
        this.suffix = suffix;
    }

    public String title() {
        return title;
    }

    /** The module suffix after {@code SOC-400-VALIDATION}, or null. */
    public String suffix() {
        return suffix;
    }
}
