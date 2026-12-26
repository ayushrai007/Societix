package com.societix.governance.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * One published version of a society document (SOC-165). It is in force from {@code effectiveFrom}
 * (a society-local date) until the next version's {@code effectiveFrom}. {@code supersededBy} is the
 * next version, recorded when that version is published.
 */
public record DocumentVersion(
        UUID id,
        UUID documentId,
        long number,
        UUID fileId,
        LocalDate effectiveFrom,
        String note,
        UUID publishedBy,
        Instant publishedAt,
        UUID supersededBy,
        Instant supersededAt) {}
