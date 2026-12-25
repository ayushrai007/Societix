package com.societix.migration.source;

/**
 * One problem found while reading a source file. The reader reports it instead of throwing, so the
 * preview can list every problem at once.
 *
 * <p>Messages never contain narration text or raw field values, because those may hold residents'
 * personal data. {@code location} names the line, record and entry, never the content.
 */
public record ReadError(String location, String message) {
}
