package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One resident a notice was sent to: their preferred channel at issue time, the available channel
 * delivery started on (the same unless the preferred provider had become unavailable), and the
 * notification event whose SOC-31 attempt log is the proof of delivery.
 */
public record NoticeRecipient(
        UUID residentId, String preferredChannel, String firstChannel, UUID notificationEventId, Instant queuedAt) {}
