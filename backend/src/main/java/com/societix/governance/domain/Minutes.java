package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * The minutes of one meeting (SOC-168). The text lives in append-only {@link MinutesRevision revisions};
 * {@code currentRevision} is the newest. A draft is circulated as a MINUTES notice and confirmed at a
 * later meeting, which freezes the circulated revision and keeps its PDF in the document repository.
 * {@code version} is the expectedVersion of every command and grows by one with each change.
 */
public record Minutes(
        UUID id,
        UUID meetingId,
        Status status,
        long version,
        long currentRevision,
        UUID createdBy,
        Instant createdAt,
        Instant updatedAt,
        Circulation circulation,
        Confirmation confirmation) {

    public enum Status { DRAFT, CIRCULATED, CONFIRMED }

    /**
     * The latest circulation: the revision published, its MINUTES notice, who circulated it and when, and
     * how many times the minutes have been circulated. It stays when a newer revision reopens the draft.
     */
    public record Circulation(long revision, UUID noticeId, UUID circulatedBy, Instant circulatedAt, int count) {}

    /**
     * The confirmation at a later meeting: the frozen revision and the SHA-256 of its text, and the PDF
     * kept as a MINUTES document version with the SHA-256 of its bytes.
     */
    public record Confirmation(
            long revision,
            UUID confirmingMeetingId,
            UUID confirmedBy,
            Instant confirmedAt,
            String textSha256,
            UUID documentId,
            UUID documentVersionId,
            UUID pdfFileId,
            String pdfSha256) {}
}
