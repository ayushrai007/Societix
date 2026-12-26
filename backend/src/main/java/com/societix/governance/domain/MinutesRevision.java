package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/** One saved text of a meeting's minutes (SOC-168). Revisions are never changed or removed. */
public record MinutesRevision(
        UUID id,
        UUID minutesId,
        long number,
        String bodyMarkdown,
        Source source,
        String note,
        UUID createdBy,
        Instant createdAt) {

    /**
     * Who wrote the revision. An {@link #AI_DRAFT} comes from the copilot (SOC-183) and only ever lands on
     * draft minutes; a person saves it again as {@link #HUMAN} before the minutes can be circulated.
     */
    public enum Source { HUMAN, AI_DRAFT }
}
