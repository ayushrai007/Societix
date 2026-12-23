package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/** The notice of a meeting exactly as issued. Immutable once stored. */
public record MeetingNotice(
        UUID id,
        UUID meetingId,
        String title,
        String body,
        int requiredNoticeDays,
        int recipientCount,
        UUID issuedBy,
        Instant issuedAt) {}
