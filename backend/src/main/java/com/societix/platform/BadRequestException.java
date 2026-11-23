package com.societix.platform;

/** Public platform error used when a module rejects malformed request values. */
public final class BadRequestException extends RuntimeException {

    private final String title;
    private final String code;

    public BadRequestException(String title, String detail, String code) {
        super(detail);
        this.title = title;
        this.code = code;
    }

    public String title() {
        return title;
    }

    public String code() {
        return code;
    }
}
