package com.societix.platform.paging;

import com.societix.platform.BadRequestException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Opaque cursors and the shared {@code limit} rule (docs/api/conventions.md section 4). A cursor is
 * the sort key of the last item returned; clients must not parse it.
 */
public final class Cursors {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 100;
    private static final String PREFIX = "c1:";

    private Cursors() {}

    public static String encode(String key) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((PREFIX + key).getBytes(StandardCharsets.UTF_8));
    }

    /** The sort key in {@code cursor}, or null for the first page. */
    public static String decode(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            throw invalidCursor();
        }
        if (!decoded.startsWith(PREFIX) || decoded.length() == PREFIX.length()) {
            throw invalidCursor();
        }
        return decoded.substring(PREFIX.length());
    }

    public static int limit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BadRequestException("Validation failed", "limit must be between 1 and " + MAX_LIMIT, null);
        }
        return limit;
    }

    public static BadRequestException invalidCursor() {
        return new BadRequestException("Validation failed", "The cursor is not valid", null);
    }
}
