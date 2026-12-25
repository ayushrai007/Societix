package com.societix.platform.notification.internal;

import java.time.Instant;
import java.util.UUID;

/**
 * One item of the caller's in-app inbox (SOC-32). {@code resourceType} and {@code resourceId} name the
 * record it is about, or are both null; the app maps them to a screen.
 */
public record InboxNotificationResponse(
        UUID id, String title, String body, String resourceType, UUID resourceId, Instant createdAt, Instant readAt) {}
