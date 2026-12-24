package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A posted {@code ADJUSTMENT} journal. It is immutable: correct it with another adjustment. */
public record LedgerAdjustment(
        UUID id,
        LocalDate date,
        long periodId,
        String reason,
        UUID postedBy,
        Instant postedAt,
        List<JournalLine> lines) {}
