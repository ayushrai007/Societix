package com.societix.migration.source;

/**
 * Caps that stop a hostile or broken file from exhausting memory. When one is reached the reader
 * stops, reports a {@link ReadError} and marks the result incomplete.
 *
 * @param maxBytes largest input accepted, in bytes (for .xlsx, the compressed file)
 * @param maxElements most XML elements, or sheet rows, read from one file
 * @param maxErrors most errors listed; further errors are counted in one final error
 */
public record ReadLimits(long maxBytes, long maxElements, int maxErrors) {

    public static final ReadLimits DEFAULT = new ReadLimits(100L * 1024 * 1024, 5_000_000, 10_000);

    public ReadLimits {
        if (maxBytes <= 0 || maxElements <= 0 || maxErrors <= 0) {
            throw new IllegalArgumentException("limits must be positive");
        }
    }
}
