package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One resident a notice was sent to: the channel used as the first rung (their preference at issue
 * time) and the notification event whose SOC-31 attempt log is the proof of delivery.
 */
public record NoticeRecipient(UUID residentId, String preferredChannel, UUID notificationEventId, Instant queuedAt) {}
