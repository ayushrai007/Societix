package com.societix.platform.web;

import com.societix.platform.BadRequestException;

/**
 * The version a state-changing request was based on (docs/api/conventions.md section 6). Commands
 * with a body take {@code expectedVersion}; commands without one take an {@code If-Match} header such
 * as {@code If-Match: "3"}. One of the two is required.
 */
public final class ExpectedVersion {

    private ExpectedVersion() {}

    public static long of(Long bodyValue, String ifMatch) {
        if (bodyValue != null) {
            if (bodyValue < 0) {
                throw invalid();
            }
            return bodyValue;
        }
        return fromIfMatch(ifMatch);
    }

    public static long fromIfMatch(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            throw new BadRequestException(
                    "Validation failed", "expectedVersion or an If-Match header is required", null);
        }
        String value = ifMatch.trim();
        if (value.startsWith("W/")) {
            value = value.substring(2);
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        try {
            long version = Long.parseLong(value);
            if (version < 0) {
                throw invalid();
            }
            return version;
        } catch (NumberFormatException exception) {
            throw invalid();
        }
    }

    private static BadRequestException invalid() {
        return new BadRequestException("Validation failed", "The expected version must be a whole number", null);
    }
}
