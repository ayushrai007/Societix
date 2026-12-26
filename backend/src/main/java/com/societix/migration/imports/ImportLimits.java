package com.societix.migration.imports;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Upload cap for import files ({@code societix.imports.max-file-bytes}, default 20 MiB). Spring's
 * multipart limits in {@code application.yml} sit just above it, so this check gives the {@code 413}.
 */
@Component
public class ImportLimits {

    private final long maxFileBytes;

    public ImportLimits(@Value("${societix.imports.max-file-bytes:20971520}") long maxFileBytes) {
        if (maxFileBytes <= 0) {
            throw new IllegalArgumentException("societix.imports.max-file-bytes must be positive");
        }
        this.maxFileBytes = maxFileBytes;
    }

    public long maxFileBytes() {
        return maxFileBytes;
    }
}
